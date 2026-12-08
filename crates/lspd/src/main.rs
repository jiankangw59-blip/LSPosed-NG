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

    if let Err(e) = uds::run_epoll_server(state) {
        eprintln!("lspd server error: {e}");
        std::process::exit(1);
    }
}
