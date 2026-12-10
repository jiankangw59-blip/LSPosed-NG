//! Pure-native Rust `lspd` daemon entrypoint (zero ART / zero `app_process`).

mod apk_scanner;
mod db;
mod memfd;
mod state;
mod uds;

use lspd_protocol::{
    DEFAULT_DATA_DIR, DEFAULT_DB_PATH, DEFAULT_MODULE_DIR, DEFAULT_SOCKET_PATH,
    FRAMEWORK_API_VERSION, FRAMEWORK_NAME, FRAMEWORK_VERSION,
};
use state::DaemonState;
use std::path::PathBuf;
use std::sync::Arc;

fn main() {
    let mut socket_path = PathBuf::from(DEFAULT_SOCKET_PATH);
    let mut db_path = PathBuf::from(DEFAULT_DB_PATH);
    let mut module_dir = PathBuf::from(DEFAULT_MODULE_DIR);
    let mut data_dir = PathBuf::from(DEFAULT_DATA_DIR);

    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--socket" => {
                if let Some(v) = args.next() {
                    socket_path = PathBuf::from(v);
                }
            }
            "--db" => {
                if let Some(v) = args.next() {
                    db_path = PathBuf::from(v);
                }
            }
            "--module-dir" => {
                if let Some(v) = args.next() {
                    module_dir = PathBuf::from(v);
                }
            }
            "--data-dir" => {
                if let Some(v) = args.next() {
                    data_dir = PathBuf::from(v);
                }
            }
            "--force" => {
                // Clean stale socket if restarting
                let _ = std::fs::remove_file(&socket_path);
            }
            "--version" | "-V" => {
                println!("{FRAMEWORK_NAME} {FRAMEWORK_VERSION} (API {FRAMEWORK_API_VERSION})");
                return;
            }
            "--help" | "-h" => {
                println!(
                    "Usage: lspd [--socket PATH] [--db PATH] [--module-dir PATH] [--data-dir PATH] [--force]"
                );
                return;
            }
            _ => {}
        }
    }

    let state = match DaemonState::new(socket_path, db_path, module_dir, data_dir) {
        Ok(s) => Arc::new(s),
        Err(e) => {
            eprintln!("lspd fatal: {e}");
            std::process::exit(1);
        }
    };

    // Run full /data/app module metadata scan asynchronously so lspd.sock is
    // listening in <15ms during post-fs-data before zygote forks system_server.
    let bg_state = Arc::clone(&state);
    std::thread::spawn(move || {
        let count = bg_state.rescan_modules();
        bg_state.push_log(
            4,
            std::process::id(),
            0,
            "lspd",
            format!("background module scan complete: {count} modules discovered"),
        );
    });

    // Lightweight persistent module log collector: streams LSPosed-NG / LSPosed-Bridge / Xposed
    // logcat lines into `/data/adb/lspd/log/modules_ng.log` (2 MiB rotated) AND daemon ring buffer
    // so sandboxed app logs and exceptions are NEVER lost when logcat rotates.
    let log_state = Arc::clone(&state);
    std::thread::spawn(move || {
        run_logcat_collector(log_state);
    });

    if let Err(e) = uds::run_epoll_server(state) {
        eprintln!("lspd server error: {e}");
        std::process::exit(1);
    }
}

fn run_logcat_collector(state: Arc<DaemonState>) {
    use std::fs::OpenOptions;
    use std::io::{BufRead, BufReader, Write};
    use std::process::{Command, Stdio};
    use std::time::Duration;

    let log_file_path = state.data_dir.join("log").join("modules_ng.log");
    let verbose_file_path = state.data_dir.join("log").join("verbose_ng.log");
    let _ = std::fs::create_dir_all(state.data_dir.join("log"));
    let _ = OpenOptions::new().create(true).append(true).open(&log_file_path);
    let _ = OpenOptions::new().create(true).append(true).open(&verbose_file_path);

    loop {
        if state.shutdown.load(std::sync::atomic::Ordering::Relaxed) {
            break;
        }
        let Ok(mut child) = Command::new("/system/bin/logcat")
            .args([
                "-v",
                "time",
                "-s",
                "LSPosed-NG:*",
                "LSPosed-Bridge:*",
                "LSPosed:*",
                "Xposed:*",
            ])
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
        else {
            std::thread::sleep(Duration::from_secs(3));
            continue;
        };

        if let Some(stdout) = child.stdout.take() {
            let reader = BufReader::new(stdout);
            for line in reader.lines().map_while(Result::ok) {
                if state.shutdown.load(std::sync::atomic::Ordering::Relaxed) {
                    let _ = child.kill();
                    return;
                }
                if line.starts_with("---------") || line.trim().is_empty() {
                    continue;
                }
                let is_bridge_or_xposed =
                    line.contains("LSPosed-Bridge") || line.contains("Xposed");
                if is_bridge_or_xposed {
                    if let Ok(meta) = std::fs::metadata(&log_file_path) {
                        if meta.len() > 2 * 1024 * 1024 {
                            let old = state.data_dir.join("log").join("modules_ng.log.old");
                            let _ = std::fs::rename(&log_file_path, old);
                        }
                    }
                    if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(&log_file_path) {
                        let _ = writeln!(f, "{line}");
                    }
                }
                // Always record full framework + bridge output into verbose_ng.log
                if let Ok(meta) = std::fs::metadata(&verbose_file_path) {
                    if meta.len() > 4 * 1024 * 1024 {
                        let old = state.data_dir.join("log").join("verbose_ng.log.old");
                        let _ = std::fs::rename(&verbose_file_path, old);
                    }
                }
                if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(&verbose_file_path) {
                    let _ = writeln!(f, "{line}");
                }
                // Parse priority char from `MM-DD HH:MM:SS.mmm L/Tag( PID): msg`
                let level = line
                    .split_whitespace()
                    .nth(2)
                    .and_then(|s| s.as_bytes().first().copied())
                    .map(|b| match b {
                        b'V' => 2,
                        b'D' => 3,
                        b'I' => 4,
                        b'W' => 5,
                        b'E' => 6,
                        b'F' => 7,
                        _ => 4,
                    })
                    .unwrap_or(4);
                state.push_log(level, 0, 0, "modlog", line);
            }
        }
        let _ = child.wait();
        std::thread::sleep(Duration::from_secs(2));
    }
}
