//! Pure-native Rust `lspctl` CLI (zero `app_process` / zero `BOOTCLASSPATH` dependency).
//! Parity with LSPosed v2.2.2 `lspctl` + KernelSU/APatch WebUI JSON bridge.

use lspd_protocol::{
    CtlRequest, CtlResponse, FrameHeader, OpCode, ScopeTarget, DEFAULT_SOCKET_PATH,
    FRAMEWORK_API_VERSION, FRAMEWORK_NAME, FRAMEWORK_VERSION, FRAME_HEADER_LEN,
};
use std::io;
use std::path::PathBuf;

fn main() {
    let raw_args: Vec<String> = std::env::args().skip(1).collect();
    let mut json_mode = false;
    let mut socket_path = PathBuf::from(DEFAULT_SOCKET_PATH);
    let mut args = Vec::new();

    let mut i = 0;
    while i < raw_args.len() {
        match raw_args[i].as_str() {
            "--json" => json_mode = true,
            "--socket" => {
                if let Some(p) = raw_args.get(i + 1) {
                    socket_path = PathBuf::from(p);
                    i += 1;
                }
            }
            "--version" | "-V" => {
                println!("{FRAMEWORK_NAME} {FRAMEWORK_VERSION} (API {FRAMEWORK_API_VERSION})");
                return;
            }
            "--help" | "-h" if args.is_empty() => {
                print_help();
                return;
            }
            other => args.push(other.to_string()),
        }
        i += 1;
    }

    if args.is_empty() {
        print_help();
        std::process::exit(2);
    }

    let req = match parse_command(&args) {
        Ok(r) => r,
        Err(msg) => {
            if json_mode {
                let r = CtlResponse::err(msg);
                println!("{}", serde_json::to_string(&r).unwrap());
            } else {
                eprintln!("error: {msg}");
            }
            std::process::exit(2);
        }
    };

    let resp = match send_ctl_request(&socket_path, &req) {
        Ok(r) => r,
        Err(e) => CtlResponse::err(format!("failed to contact lspd at {}: {e}", socket_path.display())),
    };

    if json_mode {
        println!(
            "{}",
            serde_json::to_string_pretty(&resp).unwrap_or_else(|_| "{}".into())
        );
    } else if resp.ok {
        if let Some(data) = &resp.data {
            println!(
                "{}",
                serde_json::to_string_pretty(data).unwrap_or_else(|_| "ok".into())
            );
        } else {
            println!("ok");
        }
    } else {
        eprintln!(
            "error: {}",
            resp.error.as_deref().unwrap_or("unknown daemon error")
        );
    }

    if !resp.ok {
        std::process::exit(1);
    }
}

fn parse_command(args: &[String]) -> Result<CtlRequest, String> {
    match args[0].as_str() {
        "status" => Ok(CtlRequest::Status),
        "stop" => {
            let emulated_soft_reboot = args.iter().any(|a| a == "--emulated-soft-reboot");
            Ok(CtlRequest::Stop {
                emulated_soft_reboot,
            })
        }
        "raw" => {
            let json = args
                .get(1)
                .ok_or_else(|| "usage: lspctl raw '<json>'".to_string())?;
            serde_json::from_str::<CtlRequest>(json).map_err(|e| format!("invalid raw json: {e}"))
        }
        "module" => {
            let sub = args
                .get(1)
                .map(String::as_str)
                .ok_or_else(|| "usage: lspctl module <list|show|enable|disable|disable-all|rescan>".to_string())?;
            match sub {
                "list" => {
                    let enabled_only = args.iter().any(|a| a == "--enabled");
                    let disabled_only = args.iter().any(|a| a == "--disabled");
                    Ok(CtlRequest::ModuleList {
                        enabled_only,
                        disabled_only,
                    })
                }
                "show" => {
                    let pkg = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl module show <package>".to_string())?;
                    Ok(CtlRequest::ModuleShow {
                        package_name: pkg.clone(),
                    })
                }
                "enable" => {
                    let pkg = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl module enable <package>".to_string())?;
                    Ok(CtlRequest::ModuleEnable {
                        package_name: pkg.clone(),
                    })
                }
                "disable" => {
                    let pkg = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl module disable <package>".to_string())?;
                    Ok(CtlRequest::ModuleDisable {
                        package_name: pkg.clone(),
                    })
                }
                "disable-all" => Ok(CtlRequest::ModuleDisableAll),
                "rescan" => Ok(CtlRequest::ModuleRescan),
                _ => Err(format!("unknown module subcommand: {sub}")),
            }
        }
        "scope" => {
            let sub = args
                .get(1)
                .map(String::as_str)
                .ok_or_else(|| "usage: lspctl scope <list|add|remove|set|clear|targets>".to_string())?;
            match sub {
                "list" => {
                    let module_pkg = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl scope list <module> [--user N]".to_string())?;
                    let user_id = parse_opt_i32(args, "--user");
                    Ok(CtlRequest::ScopeList {
                        module_pkg: module_pkg.clone(),
                        user_id,
                    })
                }
                "add" | "remove" | "set" => {
                    let module_pkg = args
                        .get(2)
                        .ok_or_else(|| format!("usage: lspctl scope {sub} <module> <app[:user]>..."))?;
                    let targets = parse_scope_targets(&args[3..]);
                    match sub {
                        "add" => Ok(CtlRequest::ScopeAdd {
                            module_pkg: module_pkg.clone(),
                            targets,
                        }),
                        "remove" => Ok(CtlRequest::ScopeRemove {
                            module_pkg: module_pkg.clone(),
                            targets,
                        }),
                        _ => Ok(CtlRequest::ScopeSet {
                            module_pkg: module_pkg.clone(),
                            targets,
                        }),
                    }
                }
                "clear" => {
                    let module_pkg = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl scope clear <module>".to_string())?;
                    Ok(CtlRequest::ScopeClear {
                        module_pkg: module_pkg.clone(),
                    })
                }
                "targets" => {
                    let include_system = args.iter().any(|a| a == "--system" || a == "--all");
                    let user_id = parse_opt_i32(args, "--user").unwrap_or(0);
                    Ok(CtlRequest::ScopeTargets {
                        include_system,
                        user_id,
                    })
                }
                _ => Err(format!("unknown scope subcommand: {sub}")),
            }
        }
        "hook-debug" => {
            let sub = args
                .get(1)
                .map(String::as_str)
                .ok_or_else(|| "usage: lspctl hook-debug <enable|disable|dump>".to_string())?;
            match sub {
                "enable" => Ok(CtlRequest::HookDebugEnable),
                "disable" => Ok(CtlRequest::HookDebugDisable),
                "dump" => Ok(CtlRequest::HookDebugDump),
                _ => Err(format!("unknown hook-debug subcommand: {sub}")),
            }
        }
        "logs" => {
            let sub = args.get(1).map(String::as_str).unwrap_or("tail");
            match sub {
                "tail" => {
                    let limit = parse_opt_i32(args, "--limit").unwrap_or(200).max(1) as usize;
                    Ok(CtlRequest::LogsTail { limit })
                }
                "clear" => Ok(CtlRequest::LogsClear),
                _ => Err(format!("unknown logs subcommand: {sub}")),
            }
        }
        "settings" => {
            let sub = args.get(1).map(String::as_str).unwrap_or("get");
            match sub {
                "get" => Ok(CtlRequest::SettingsGet),
                "set" => {
                    let key = args
                        .get(2)
                        .ok_or_else(|| "usage: lspctl settings set <key> <true|false>".to_string())?;
                    let val = args
                        .get(3)
                        .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
                        .ok_or_else(|| "usage: lspctl settings set <key> <true|false>".to_string())?;
                    Ok(CtlRequest::SettingsUpdate {
                        verbose_log: (key == "verbose_log").then_some(val),
                        dex2oat_wrapper: (key == "dex2oat_wrapper").then_some(val),
                        enable_resources_hook: (key == "enable_resources_hook").then_some(val),
                        hide_from_non_scoped: (key == "hide_from_non_scoped").then_some(val),
                    })
                }
                _ => Err(format!("unknown settings subcommand: {sub}")),
            }
        }
        other => Err(format!("unknown command: {other}")),
    }
}

fn parse_opt_i32(args: &[String], flag: &str) -> Option<i32> {
    args.windows(2)
        .find(|w| w[0] == flag)
        .and_then(|w| w[1].parse::<i32>().ok())
}

fn parse_scope_targets(items: &[String]) -> Vec<ScopeTarget> {
    items
        .iter()
        .filter(|s| !s.starts_with('-'))
        .map(|raw| {
            if let Some((pkg, uid_str)) = raw.rsplit_once(':') {
                let user_id = uid_str.parse::<i32>().unwrap_or(0);
                ScopeTarget {
                    app_pkg_name: pkg.to_string(),
                    user_id,
                }
            } else {
                ScopeTarget {
                    app_pkg_name: raw.clone(),
                    user_id: 0,
                }
            }
        })
        .collect()
}

fn print_help() {
    println!(
        "{FRAMEWORK_NAME} {FRAMEWORK_VERSION} (API {FRAMEWORK_API_VERSION}) — Native CLI\n\n\
         USAGE:\n  lspctl [--json] [--socket PATH] <COMMAND>\n\n\
         COMMANDS:\n\
           status                                       Show daemon status, RSS & API info\n\
           stop [--emulated-soft-reboot]                Stop lspd daemon\n\
           module list [--enabled|--disabled]           List discovered Xposed modules\n\
           module show <pkg>                            Show module metadata & scope\n\
           module enable|disable <pkg>                  Toggle module state\n\
           module disable-all                           Disable all modules\n\
           module rescan                                Rescan /data/app for Xposed modules\n\
           scope list <module> [--user N]               List module scope\n\
           scope add|remove|set <module> <app[:u]>...   Modify module scope\n\
           scope clear <module>                         Clear module scope\n\
           scope targets [--system] [--user N]          List installed target apps\n\
           hook-debug enable|disable|dump               Manage runtime hook debug trace\n\
           logs tail [--limit N] | clear                Inspect or clear daemon ring logs\n\
           settings get | set <key> <true|false>        Inspect or update daemon settings\n\
           raw '<json>'                                 Send raw CtlRequest JSON (WebUI bridge)"
    );
}

#[cfg(unix)]
fn send_ctl_request(socket_path: &PathBuf, req: &CtlRequest) -> io::Result<CtlResponse> {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;

    let mut stream = UnixStream::connect(socket_path)?;
    let payload = serde_json::to_vec(req)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e))?;
    let hdr = FrameHeader::new(OpCode::CtlRequest, payload.len(), 0);
    stream.write_all(&hdr.to_bytes())?;
    stream.write_all(&payload)?;
    stream.flush()?;

    let mut resp_hdr_buf = [0u8; FRAME_HEADER_LEN];
    stream.read_exact(&mut resp_hdr_buf)?;
    let resp_hdr = FrameHeader::from_bytes(&resp_hdr_buf)?;
    let mut resp_body = vec![0u8; resp_hdr.payload_len as usize];
    if !resp_body.is_empty() {
        stream.read_exact(&mut resp_body)?;
    }

    serde_json::from_slice::<CtlResponse>(&resp_body)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))
}

#[cfg(not(unix))]
fn send_ctl_request(_socket_path: &PathBuf, _req: &CtlRequest) -> io::Result<CtlResponse> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "lspctl UDS client runs on Android/Linux targets",
    ))
}
