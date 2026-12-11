//! Core daemon state, scope evaluator, memfd asset manager, and control dispatcher.

use crate::apk_scanner::{
    extract_apk_dex_blobs, inspect_module_apk, scan_installed_packages, scan_xposed_modules,
    ParsedModuleMeta,
};
use crate::db::ConfigDb;
use crate::memfd::MemfdCache;
use lspd_protocol::{
    api_flags, CtlRequest, CtlResponse, DaemonSettings, DaemonStatus, HookDebugEntry,
    InjectedModuleDescriptor, LogEntry, ModuleSummary, PreloadedPrefBlob, TargetAbi,
    ZygiskCheckReply, ZygiskCheckRequest, FRAMEWORK_API_VERSION, FRAMEWORK_NAME,
    FRAMEWORK_VERSION, FRAMEWORK_VERSION_CODE,
};
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

const MAX_LOG_ENTRIES: usize = 2000;
const MAX_HOOK_DEBUG_ENTRIES: usize = 4096;

pub struct DaemonState {
    pub started_at: Instant,
    pub socket_path: PathBuf,
    pub db_path: PathBuf,
    pub module_dir: PathBuf,
    pub data_dir: PathBuf,
    pub shutdown: AtomicBool,
    pub active_injections: AtomicU64,
    pub skipped_non_scoped: AtomicU64,
    pub bridge_tx_code: u32,
    pub bridge_token_seed: u32,
    pub inner: Mutex<InnerState>,
}

fn read_random_u32_pair() -> (u32, u32) {
    let mut buf = [0u8; 8];
    if let Ok(mut f) = std::fs::File::open("/dev/urandom") {
        use std::io::Read;
        if f.read_exact(&mut buf).is_ok() {
            let a = u32::from_le_bytes([buf[0], buf[1], buf[2], buf[3]]);
            let b = u32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
            return (a, b);
        }
    }
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let mix = nanos ^ ((std::process::id() as u64) << 17) ^ 0xA5A5_5A5A_3C3C_C3C3;
    ((mix as u32), ((mix >> 32) as u32))
}

fn generate_stealth_bridge_channel() -> (u32, u32) {
    let (r1, r2) = read_random_u32_pair();
    // Pick a per-boot random Binder transaction code in [0x21000001, 0x5EFFFFFF],
    // strictly outside standard AOSP Binder codes and legacy probed codes
    // (0x5F4C5350 '_LSP', 0x5F535549 '_SUI', 0x5F5F5352 '__SR', 1857388951 Pumpcin).
    let span: u32 = 0x5EFF_FFFF - 0x2100_0001;
    let tx_code = 0x2100_0001 + (r1 % span);
    let token_seed = if r2 == 0 { 0x4D2A_91E7 } else { r2 };
    (tx_code, token_seed)
}

pub struct InnerState {
    pub db: ConfigDb,
    pub settings: DaemonSettings,
    pub memfd: MemfdCache,
    pub fw_dex_bytes: HashMap<String, Vec<u8>>,
    pub module_meta: HashMap<String, ParsedModuleMeta>,
    pub logs: VecDeque<LogEntry>,
    pub hook_debug: VecDeque<HookDebugEntry>,
}

impl DaemonState {
    pub fn new(
        socket_path: PathBuf,
        db_path: PathBuf,
        module_dir: PathBuf,
        data_dir: PathBuf,
    ) -> Result<Self, String> {
        let db = ConfigDb::open(&db_path).map_err(|e| format!("open db failed: {e}"))?;
        let settings = db.load_settings();
        let mut memfd = MemfdCache::new();
        let fw_dex_bytes = preload_framework_assets(&module_dir, &mut memfd);

        let (bridge_tx_code, bridge_token_seed) = generate_stealth_bridge_channel();

        let state = Self {
            started_at: Instant::now(),
            socket_path,
            db_path,
            module_dir,
            data_dir,
            shutdown: AtomicBool::new(false),
            active_injections: AtomicU64::new(0),
            skipped_non_scoped: AtomicU64::new(0),
            bridge_tx_code,
            bridge_token_seed,
            inner: Mutex::new(InnerState {
                db,
                settings,
                memfd,
                fw_dex_bytes,
                module_meta: HashMap::new(),
                logs: VecDeque::with_capacity(MAX_LOG_ENTRIES),
                hook_debug: VecDeque::with_capacity(256),
            }),
        };

        ensure_webview_permissions();

        state.push_log(
            4,
            std::process::id(),
            0,
            "lspd",
            format!(
                "{FRAMEWORK_NAME} {FRAMEWORK_VERSION} (API {FRAMEWORK_API_VERSION}) daemon initialized (async module scan pending)"
            ),
        );
        Ok(state)
    }

    pub fn rescan_modules(&self) -> usize {
        let discovered = scan_xposed_modules();
        let mut guard = self.inner.lock().unwrap();
        let mut present = Vec::with_capacity(discovered.len());

        for meta in discovered {
            present.push(meta.package_name.clone());
            let _ = guard
                .db
                .upsert_module(&meta.package_name, &meta.apk_path, false);
            guard.module_meta.insert(meta.package_name.clone(), meta);
        }

        // Also refresh metadata for any rows already in DB (e.g. migrated from LSPosed v2.x)
        if let Ok(rows) = guard.db.list_modules() {
            for row in rows {
                if !guard.module_meta.contains_key(&row.module_pkg_name) {
                    if let Some(meta) =
                        inspect_module_apk(&row.module_pkg_name, Path::new(&row.apk_path))
                    {
                        guard.module_meta.insert(row.module_pkg_name.clone(), meta);
                    }
                }
            }
        }

        present.len()
    }

    pub fn push_log(&self, level: u8, pid: u32, uid: u32, tag: impl Into<String>, msg: impl Into<String>) {
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let mut guard = self.inner.lock().unwrap();
        if guard.logs.len() >= MAX_LOG_ENTRIES {
            guard.logs.pop_front();
        }
        guard.logs.push_back(LogEntry {
            timestamp_ms: ts,
            level,
            pid,
            uid,
            tag: tag.into(),
            message: msg.into(),
        });
    }

    pub fn record_hook_debug(&self, entry: HookDebugEntry) {
        let mut guard = self.inner.lock().unwrap();
        if !guard.settings.hook_debug_enabled {
            return;
        }
        if guard.hook_debug.len() >= MAX_HOOK_DEBUG_ENTRIES {
            guard.hook_debug.pop_front();
        }
        guard.hook_debug.push_back(entry);
    }

    /// Hot path: evaluate whether `req` is in scope for any enabled module.
    /// Returns `(reply, list_of_raw_fds_to_send_via_SCM_RIGHTS)`.
    #[cfg(unix)]
    pub fn handle_zygisk_check(&self, req: &ZygiskCheckRequest) -> (ZygiskCheckReply, Vec<i32>) {
        let user_id = (req.uid / 100_000) as i32;
        let mut guard = self.inner.lock().unwrap();

        let matched = match guard
            .db
            .modules_for_target(&req.package_name, user_id, req.is_system_server)
        {
            Ok(list) => list,
            Err(_) => Vec::new(),
        };

        // Original LSPosed parity: when an enabled Xposed module's OWN app launches,
        // inject SelfXposedService (IXposedService Binder + MODE_WORLD_READABLE) so the module
        // UI sees "LSPosed 已连接 / 模块已激活" and can read/write RemotePreferences & scope!
        let self_module_row = if !req.is_system_server {
            guard
                .db
                .get_module(&req.package_name)
                .ok()
                .flatten()
                .filter(|r| r.enabled)
        } else {
            None
        };

        let is_parasitic_host = !req.is_system_server
            && (req.uid % 100_000) == 2000
            && req.process_name == "org.lsposed.manager";
        if is_parasitic_host {
            ensure_webview_permissions();
        }

        if !req.is_system_server
            && !is_parasitic_host
            && matched.is_empty()
            && self_module_row.is_none()
        {
            self.skipped_non_scoped.fetch_add(1, Ordering::Relaxed);
            return (ZygiskCheckReply::skip(), Vec::new());
        }

        self.active_injections.fetch_add(1, Ordering::Relaxed);

        let mut flags = 0u8;
        if guard.settings.hook_debug_enabled {
            flags |= api_flags::HOOK_DEBUG;
        }
        if guard.settings.verbose_log {
            flags |= api_flags::VERBOSE_LOG;
        }
        if guard.settings.enable_resources_hook {
            flags |= api_flags::ENABLE_RESOURCES_HOOK;
        }
        if self_module_row.is_some() {
            flags |= api_flags::IS_SELF_MODULE;
        }
        if is_parasitic_host {
            flags |= api_flags::IS_PARASITIC_HOST;
        }

        // Collect module metadata and determine exact API layers needed (82 vs 100–102)
        let mut resolved = Vec::with_capacity(matched.len() + usize::from(self_module_row.is_some()));
        for row in matched {
            let meta = if let Some(cached) = guard.module_meta.get(&row.module_pkg_name).cloned() {
                Some(cached)
            } else if let Some(parsed) =
                inspect_module_apk(&row.module_pkg_name, Path::new(&row.apk_path))
            {
                guard
                    .module_meta
                    .insert(row.module_pkg_name.clone(), parsed.clone());
                Some(parsed)
            } else {
                None
            };

            let (api_ver, mod_flags, init_classes, native_libs) = if let Some(m) = meta {
                let mut mf = 0u16;
                if m.static_scope {
                    mf |= 1 << 0;
                }
                if m.supports_hot_reload {
                    mf |= 1 << 1;
                }
                if m.protective_exception_mode {
                    mf |= 1 << 2;
                }
                (
                    m.api_version,
                    mf,
                    m.init_classes.join("\n"),
                    m.native_libs.join("\n"),
                )
            } else {
                (82, 0, String::new(), String::new())
            };

            if api_ver >= 101 {
                flags |= api_flags::NEED_API_102;
            } else if api_ver == 100 {
                flags |= api_flags::NEED_API_100;
            } else {
                flags |= api_flags::NEED_API_82;
            }
            resolved.push((row, api_ver, mod_flags, init_classes, native_libs));
        }

        // If this process is an enabled module's own app and isn't already in `resolved`,
        // append a lightweight self-descriptor (init_classes="" so it doesn't hook itself unless scoped,
        // while delivering its prefs + scope list for SelfXposedService!).
        let self_scope_list: Option<String> = if let Some(self_row) = self_module_row {
            let scope_rows = guard
                .db
                .list_scope(&self_row.module_pkg_name, None)
                .unwrap_or_default();
            let joined = scope_rows
                .into_iter()
                .map(|s| s.app_pkg_name)
                .collect::<Vec<_>>()
                .join("\n");
            if !resolved.iter().any(|(r, _, _, _, _)| r.module_pkg_name == self_row.module_pkg_name) {
                resolved.push((self_row, 102, 0, String::new(), String::new()));
            }
            Some(joined)
        } else {
            None
        };

        let core_dex = guard
            .fw_dex_bytes
            .get("framework-core.dex")
            .cloned()
            .unwrap_or_default();
        // Always include framework-api82.dex (32 KB) whenever ANY module injects,
        // so hybrid API 100/101/102 modules (e.g. me.feimeng.vip, ShortX, YukiHookAPI)
        // can also call de.robv.android.xposed.XposedBridge / XposedHelpers just like LSPosed v2.2.2!
        let need_any_api = (flags & (api_flags::NEED_API_82 | api_flags::NEED_API_100 | api_flags::NEED_API_102)) != 0;
        let api82_dex = if need_any_api {
            guard
                .fw_dex_bytes
                .get("framework-api82.dex")
                .cloned()
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        let api100_dex = if (flags & api_flags::NEED_API_100) != 0 {
            guard
                .fw_dex_bytes
                .get("framework-api100.dex")
                .cloned()
                .unwrap_or_default()
        } else {
            Vec::new()
        };
        let api102_dex = if (flags & api_flags::NEED_API_102) != 0 {
            guard
                .fw_dex_bytes
                .get("framework-api102.dex")
                .cloned()
                .unwrap_or_default()
        } else {
            Vec::new()
        };

        // Release mutex BEFORE reading module shared_prefs / small DEX blobs on demand
        // so lspd stays non-blocking and keeps RSS pinned around ~6-8 MB.
        // Encode SQLite `module_configs` Java-serialized BLOBs losslessly as base64 inside
        // `{"__lspn_jser__":{...}}` so RemotePreferences deserializes exact Java types!
        let misc_path = guard.db.get_misc_path();
        let mut sqlite_prefs: HashMap<String, Vec<PreloadedPrefBlob>> = HashMap::new();
        for (row, _, _, _, _) in &resolved {
            let mut effective_uid = user_id;
            let mut groups = guard
                .db
                .list_remote_pref_groups(&row.module_pkg_name, effective_uid)
                .unwrap_or_default();
            if groups.is_empty() && effective_uid != 0 {
                effective_uid = 0;
                groups = guard
                    .db
                    .list_remote_pref_groups(&row.module_pkg_name, 0)
                    .unwrap_or_default();
            }
            let mut list = Vec::new();
            for g in groups {
                if let Ok(map) = guard.db.get_remote_prefs(&row.module_pkg_name, effective_uid, &g) {
                    if let Some(encoded) = encode_jser_pref_map(&map) {
                        list.push(PreloadedPrefBlob {
                            group_name: g,
                            content: encoded,
                        });
                    }
                }
            }
            if !list.is_empty() {
                sqlite_prefs.insert(row.module_pkg_name.clone(), list);
            }
        }
        drop(guard);

        let mut descriptors = Vec::with_capacity(resolved.len());

        for (row, api_version, mod_flags, init_classes, native_libs) in resolved {
            // PathClassLoader loads directly from `row.apk_path` (100% original LSPosed parity,
            // preserving real APK path for anti-tamper checks & ClassLoader.getResource()).
            // Only extract fallback DEX blobs if the APK path is unreadable by normal apps.
            let dex_blobs = if !init_classes.is_empty() && !row.apk_path.starts_with("/data/app/") {
                extract_apk_dex_blobs(Path::new(&row.apk_path))
            } else {
                Vec::new()
            };

            let (mut prefs, live_overrides) =
                collect_module_prefs(&row.module_pkg_name, user_id, misc_path.as_deref());
            let mut db_groups = std::collections::HashSet::new();
            if let Some(db_prefs) = sqlite_prefs.remove(&row.module_pkg_name) {
                for p in &db_prefs {
                    db_groups.insert(p.group_name.clone());
                }
                prefs.extend(db_prefs);
            }
            for ov in live_overrides {
                if !db_groups.contains(&ov.group_name) {
                    prefs.push(ov);
                }
            }
            if row.module_pkg_name == req.package_name {
                if let Some(ref scope_str) = self_scope_list {
                    prefs.push(PreloadedPrefBlob {
                        group_name: "__lspn_self_scope__".to_string(),
                        content: scope_str.clone(),
                    });
                }
            }

            descriptors.push(InjectedModuleDescriptor {
                api_version,
                flags: mod_flags,
                package_name: row.module_pkg_name,
                apk_path: row.apk_path,
                init_classes,
                native_libs,
                dex_blobs,
                prefs,
            });
        }

        (
            ZygiskCheckReply {
                inject: true,
                api_flags: flags,
                bridge_tx_code: self.bridge_tx_code,
                bridge_token_seed: self.bridge_token_seed,
                core_dex,
                api82_dex,
                api100_dex,
                api102_dex,
                modules: descriptors,
            },
            Vec::new(),
        )
    }

    pub fn is_dex2oat_wrapper_enabled(&self) -> bool {
        self.inner.lock().unwrap().settings.dex2oat_wrapper
    }

    pub fn handle_remote_prefs(&self, module_pkg: &str, user_id: i32, group: &str) -> Vec<u8> {
        let guard = self.inner.lock().unwrap();
        let misc_path = guard.db.get_misc_path();
        let mut map = guard
            .db
            .get_remote_prefs(module_pkg, user_id, group)
            .unwrap_or_default();
        if map.is_empty() && user_id != 0 {
            map = guard
                .db
                .get_remote_prefs(module_pkg, 0, group)
                .unwrap_or_default();
        }
        drop(guard);

        if let Some(encoded) = encode_jser_pref_map(&map) {
            return encoded.into_bytes();
        }
        // Fallback to XML prefs under misc_path or app shared_prefs
        let (base, overrides) = collect_module_prefs(module_pkg, user_id, misc_path.as_deref());
        for p in overrides.into_iter().chain(base.into_iter()) {
            if p.group_name == group || p.group_name == group.trim_end_matches(".xml") {
                return p.content.into_bytes();
            }
        }
        if user_id != 0 {
            let (base0, overrides0) = collect_module_prefs(module_pkg, 0, misc_path.as_deref());
            for p in overrides0.into_iter().chain(base0.into_iter()) {
                if p.group_name == group || p.group_name == group.trim_end_matches(".xml") {
                    return p.content.into_bytes();
                }
            }
        }
        b"{}".to_vec()
    }

    pub fn handle_remote_prefs_set(&self, payload: &[u8]) -> Vec<u8> {
        let Ok(v) = serde_json::from_slice::<serde_json::Value>(payload) else {
            return b"{\"ok\":false}".to_vec();
        };
        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
        let user_id = v["user_id"].as_i64().unwrap_or(0) as i32;
        let group = v["group"].as_str().unwrap_or("default");
        let clear = v["clear"].as_bool().unwrap_or(false);
        let deletes: Vec<String> = v["delete"]
            .as_array()
            .map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect())
            .unwrap_or_default();
        let mut puts: Vec<(String, Vec<u8>)> = Vec::new();
        if let Some(obj) = v["put_b64"].as_object() {
            for (k, val) in obj {
                if let Some(b64) = val.as_str() {
                    if let Some(bytes) = b64_decode(b64) {
                        puts.push((k.clone(), bytes));
                    }
                }
            }
        }
        let guard = self.inner.lock().unwrap();
        let ok = guard
            .db
            .update_remote_prefs(module_pkg, user_id, group, clear, &deletes, &puts)
            .is_ok();
        if ok {
            b"{\"ok\":true}".to_vec()
        } else {
            b"{\"ok\":false}".to_vec()
        }
    }

    pub fn handle_remote_prefs_delete(&self, payload: &[u8]) -> Vec<u8> {
        let Ok(v) = serde_json::from_slice::<serde_json::Value>(payload) else {
            return b"{\"ok\":false}".to_vec();
        };
        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
        let user_id = v["user_id"].as_i64().unwrap_or(0) as i32;
        let group = v["group"].as_str().unwrap_or("default");
        let guard = self.inner.lock().unwrap();
        let ok = guard.db.delete_remote_prefs(module_pkg, user_id, group).is_ok();
        if ok {
            b"{\"ok\":true}".to_vec()
        } else {
            b"{\"ok\":false}".to_vec()
        }
    }

    pub fn remote_files_dir(&self, module_pkg: &str) -> PathBuf {
        let safe: String = module_pkg
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || *c == '.' || *c == '_')
            .collect();
        let misc_path = self.inner.lock().unwrap().db.get_misc_path();
        if let Some(mp) = misc_path {
            let candidate = PathBuf::from(&mp).join("prefs").join(&safe).join("files");
            if candidate.is_dir() {
                return candidate;
            }
            let alt = PathBuf::from(&mp).join("remote").join(&safe);
            if alt.is_dir() {
                return alt;
            }
        }
        let dir = self.data_dir.join("remote").join(safe).join("files");
        let _ = std::fs::create_dir_all(&dir);
        label_lsposed_file_path(&dir);
        dir
    }

    pub fn list_remote_files(&self, module_pkg: &str) -> Vec<String> {
        let dir = self.remote_files_dir(module_pkg);
        let Ok(entries) = std::fs::read_dir(dir) else {
            return Vec::new();
        };
        let mut names = Vec::new();
        for e in entries.flatten() {
            if e.path().is_file() {
                if let Some(n) = e.file_name().to_str() {
                    names.push(n.to_string());
                }
            }
        }
        names.sort();
        names
    }

    pub fn delete_remote_file(&self, module_pkg: &str, name: &str) -> bool {
        if name.is_empty() || name.contains('/') || name.contains("..") {
            return false;
        }
        let path = self.remote_files_dir(module_pkg).join(name);
        std::fs::remove_file(path).is_ok()
    }

    pub fn log_file_path(&self, verbose: bool) -> PathBuf {
        let dir = self.data_dir.join("log");
        let _ = std::fs::create_dir_all(&dir);
        label_lsposed_file_path(&dir);
        if verbose {
            dir.join("verbose_ng.log")
        } else {
            dir.join("modules_ng.log")
        }
    }

    pub fn clear_log_file(&self, verbose: bool) -> bool {
        let path = self.log_file_path(verbose);
        let _ = std::fs::write(&path, b"");
        if !verbose {
            self.inner.lock().unwrap().logs.clear();
        }
        true
    }

    pub fn dump_hook_debug_file(&self) -> String {
        let dir = self.data_dir.join("log");
        let _ = std::fs::create_dir_all(&dir);
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let path = dir.join(format!("hook-debug-{ts}.txt"));
        let guard = self.inner.lock().unwrap();
        let mut body = String::new();
        for e in &guard.hook_debug {
            body.push_str(&format!(
                "[pid={} proc={}] mod={} api={} prio={} id={} target={}\n",
                e.pid, e.process_name, e.module_pkg, e.api_version, e.priority, e.hook_id, e.target_method
            ));
        }
        let _ = std::fs::write(&path, body.as_bytes());
        path.to_string_lossy().into_owned()
    }

    /// Unified JSON RPC handler for `system_server`'s official `ILSPManagerService` implementation.
    pub fn handle_manager_op(&self, payload: &[u8]) -> Vec<u8> {
        let Ok(v) = serde_json::from_slice::<serde_json::Value>(payload) else {
            return b"{\"ok\":false,\"error\":\"bad json\"}".to_vec();
        };
        let op = v["op"].as_str().unwrap_or("");
        let resp = match op {
            "get_settings" => {
                let guard = self.inner.lock().unwrap();
                serde_json::json!({
                    "ok": true,
                    "settings": guard.settings,
                    "misc_path": guard.db.get_misc_path().unwrap_or_default(),
                    "active_injections": self.active_injections.load(Ordering::Relaxed),
                })
            }
            "set_setting" => {
                let key = v["key"].as_str().unwrap_or("");
                let val = v["value"].as_bool().unwrap_or(false);
                let mut guard = self.inner.lock().unwrap();
                match key {
                    "verbose_log" => guard.settings.verbose_log = val,
                    "log_to_daemon" => guard.settings.log_to_daemon = val,
                    "status_notification" => guard.settings.status_notification = val,
                    "dex_obfuscate" => guard.settings.dex_obfuscate = val,
                    "api_protection" => guard.settings.api_protection = val,
                    "hook_debug_enabled" => guard.settings.hook_debug_enabled = val,
                    "cli_enabled" => guard.settings.cli_enabled = val,
                    "disable_safe_mode" => guard.settings.disable_safe_mode = val,
                    "dex2oat_wrapper" => guard.settings.dex2oat_wrapper = val,
                    "enable_resources_hook" => guard.settings.enable_resources_hook = val,
                    "force_show_icons" => guard.settings.force_show_icons = val,
                    _ => {}
                }
                let s = guard.settings.clone();
                let _ = guard.db.save_settings(&s);
                serde_json::json!({ "ok": true })
            }
            "get_modules_full" => {
                let guard = self.inner.lock().unwrap();
                let rows = guard.db.list_modules().unwrap_or_default();
                let mut list = Vec::with_capacity(rows.len());
                for row in rows {
                    let meta = guard.module_meta.get(&row.module_pkg_name);
                    let enabled_users = guard
                        .db
                        .get_module_enabled_users(&row.module_pkg_name)
                        .unwrap_or_default();
                    list.push(serde_json::json!({
                        "package_name": row.module_pkg_name,
                        "apk_path": row.apk_path,
                        "enabled": row.enabled,
                        "api_version": meta.map(|m| m.api_version).unwrap_or(82),
                        "min_api_version": meta.map(|m| m.min_api_version).unwrap_or(82),
                        "static_scope": meta.map(|m| m.static_scope).unwrap_or(false),
                        "supports_hot_reload": meta.map(|m| m.supports_hot_reload).unwrap_or(false),
                        "description": meta.map(|m| m.description.clone()).unwrap_or_default(),
                        "default_scope": meta.map(|m| m.default_scope.clone()).unwrap_or_default(),
                        "enabled_users": enabled_users,
                    }));
                }
                serde_json::json!({ "ok": true, "modules": list })
            }
            "get_enabled_by_user" => {
                let guard = self.inner.lock().unwrap();
                let map = guard.db.get_enabled_modules_by_user().unwrap_or_default();
                serde_json::json!({ "ok": true, "users": map })
            }
            "set_module_enabled_user" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let user_id = v["user_id"].as_i64().unwrap_or(0) as i32;
                let enabled = v["enabled"].as_bool().unwrap_or(false);
                let guard = self.inner.lock().unwrap();
                let ok = guard
                    .db
                    .set_module_enabled_user(pkg, user_id, enabled)
                    .unwrap_or(false);
                serde_json::json!({ "ok": ok })
            }
            "get_scope" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let guard = self.inner.lock().unwrap();
                let list = guard.db.list_scope(pkg, None).unwrap_or_default();
                serde_json::json!({ "ok": true, "scope": list })
            }
            "set_scope" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let targets: Vec<lspd_protocol::ScopeTarget> =
                    serde_json::from_value(v["targets"].clone()).unwrap_or_default();
                let guard = self.inner.lock().unwrap();
                let ok = guard.db.set_scope(pkg, &targets).unwrap_or(false);
                serde_json::json!({ "ok": ok })
            }
            "update_scope_batch" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let added: Vec<lspd_protocol::ScopeTarget> =
                    serde_json::from_value(v["added"].clone()).unwrap_or_default();
                let removed: Vec<lspd_protocol::ScopeTarget> =
                    serde_json::from_value(v["removed"].clone()).unwrap_or_default();
                let guard = self.inner.lock().unwrap();
                let ok = guard
                    .db
                    .update_scope_batch(pkg, &added, &removed)
                    .unwrap_or(false);
                serde_json::json!({ "ok": ok })
            }
            "set_scope_request_blocked" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let user_id = v["user_id"].as_i64().unwrap_or(0) as i32;
                let blocked = v["blocked"].as_bool().unwrap_or(false);
                let guard = self.inner.lock().unwrap();
                let ok = guard
                    .db
                    .set_scope_request_blocked(pkg, user_id, blocked)
                    .is_ok();
                serde_json::json!({ "ok": ok })
            }
            "get_automatic_add" => {
                let guard = self.inner.lock().unwrap();
                let list = guard.db.get_automatic_add_modules();
                serde_json::json!({ "ok": true, "modules": list })
            }
            "set_automatic_add" => {
                let pkg = v["package_name"].as_str().unwrap_or("");
                let enabled = v["enabled"].as_bool().unwrap_or(false);
                let guard = self.inner.lock().unwrap();
                let ok = guard.db.set_automatic_add(pkg, enabled).unwrap_or(false);
                serde_json::json!({ "ok": ok })
            }
            "clear_logs" => {
                let verbose = v["verbose"].as_bool().unwrap_or(false);
                let ok = self.clear_log_file(verbose);
                serde_json::json!({ "ok": ok })
            }
            "dump_hook_debug" => {
                let path = self.dump_hook_debug_file();
                serde_json::json!({ "ok": true, "path": path })
            }
            "rescan_modules" => {
                let count = self.rescan_modules();
                serde_json::json!({ "ok": true, "discovered": count })
            }
            _ => serde_json::json!({ "ok": false, "error": "unknown manager op" }),
        };
        serde_json::to_vec(&resp).unwrap_or_else(|_| b"{\"ok\":false}".to_vec())
    }

    pub fn handle_ctl(&self, req: CtlRequest) -> CtlResponse {
        match req {
            CtlRequest::Status => {
                let guard = self.inner.lock().unwrap();
                let modules = guard.db.list_modules().unwrap_or_default();
                let enabled_modules = modules.iter().filter(|m| m.enabled).count();
                let status = DaemonStatus {
                    framework_name: FRAMEWORK_NAME.into(),
                    framework_version: FRAMEWORK_VERSION.into(),
                    framework_version_code: FRAMEWORK_VERSION_CODE,
                    api_version: FRAMEWORK_API_VERSION,
                    pid: std::process::id(),
                    uptime_secs: self.started_at.elapsed().as_secs(),
                    rss_kb: read_self_rss_kb(),
                    total_modules: modules.len(),
                    enabled_modules,
                    active_injections: self.active_injections.load(Ordering::Relaxed),
                    skipped_non_scoped: self.skipped_non_scoped.load(Ordering::Relaxed),
                    hook_debug_enabled: guard.settings.hook_debug_enabled,
                    dex2oat_wrapper_enabled: guard.settings.dex2oat_wrapper,
                    socket_path: self.socket_path.to_string_lossy().into_owned(),
                    db_path: self.db_path.to_string_lossy().into_owned(),
                    android_version: read_prop("ro.build.version.release"),
                    android_sdk: read_prop("ro.build.version.sdk"),
                    abi: read_prop("ro.product.cpu.abi"),
                    kernel: std::fs::read_to_string("/proc/sys/kernel/osrelease")
                        .map(|s| s.trim().to_string())
                        .unwrap_or_default(),
                    memfd_cached_assets: guard.memfd.keys(),
                };
                CtlResponse::ok(status)
            }
            CtlRequest::Stop {
                emulated_soft_reboot,
            } => {
                self.push_log(
                    4,
                    std::process::id(),
                    0,
                    "lspd",
                    format!("shutdown requested (emulated_soft_reboot={emulated_soft_reboot})"),
                );
                self.shutdown.store(true, Ordering::SeqCst);
                CtlResponse::ok(serde_json::json!({
                    "stopping": true,
                    "emulated_soft_reboot": emulated_soft_reboot
                }))
            }
            CtlRequest::ModuleList {
                enabled_only,
                disabled_only,
            } => {
                let guard = self.inner.lock().unwrap();
                let rows = match guard.db.list_modules() {
                    Ok(r) => r,
                    Err(e) => return CtlResponse::err(e.to_string()),
                };
                let mut out = Vec::new();
                for row in rows {
                    if enabled_only && !row.enabled {
                        continue;
                    }
                    if disabled_only && row.enabled {
                        continue;
                    }
                    let meta = guard.module_meta.get(&row.module_pkg_name);
                    let scope_count = guard.db.scope_count_by_pkg(&row.module_pkg_name).unwrap_or(0);
                    out.push(ModuleSummary {
                        mid: row.mid,
                        package_name: row.module_pkg_name,
                        apk_path: row.apk_path,
                        enabled: row.enabled,
                        api_version: meta.map(|m| m.api_version).unwrap_or(82),
                        min_api_version: meta.map(|m| m.min_api_version).unwrap_or(82),
                        description: meta.map(|m| m.description.clone()).unwrap_or_default(),
                        init_classes: meta.map(|m| m.init_classes.clone()).unwrap_or_default(),
                        default_scope: meta.map(|m| m.default_scope.clone()).unwrap_or_default(),
                        scope_count,
                        static_scope: meta.map(|m| m.static_scope).unwrap_or(false),
                    });
                }
                CtlResponse::ok(out)
            }
            CtlRequest::ModuleShow { package_name } => {
                let guard = self.inner.lock().unwrap();
                let Ok(Some(row)) = guard.db.get_module(&package_name) else {
                    return CtlResponse::err(format!("module not found: {package_name}"));
                };
                let meta = guard.module_meta.get(&package_name);
                let scope = guard.db.list_scope(&package_name, None).unwrap_or_default();
                let summary = ModuleSummary {
                    mid: row.mid,
                    package_name: row.module_pkg_name,
                    apk_path: row.apk_path,
                    enabled: row.enabled,
                    api_version: meta.map(|m| m.api_version).unwrap_or(82),
                    min_api_version: meta.map(|m| m.min_api_version).unwrap_or(82),
                    description: meta.map(|m| m.description.clone()).unwrap_or_default(),
                    init_classes: meta.map(|m| m.init_classes.clone()).unwrap_or_default(),
                    default_scope: meta.map(|m| m.default_scope.clone()).unwrap_or_default(),
                    scope_count: scope.len(),
                    static_scope: meta.map(|m| m.static_scope).unwrap_or(false),
                };
                CtlResponse::ok(serde_json::json!({
                    "module": summary,
                    "scope": scope
                }))
            }
            CtlRequest::ModuleEnable { package_name } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.set_module_enabled(&package_name, true) {
                    Ok(true) => {
                        CtlResponse::ok(serde_json::json!({ "package_name": package_name, "enabled": true }))
                    }
                    Ok(false) => CtlResponse::err(format!("module not found: {package_name}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ModuleDisable { package_name } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.set_module_enabled(&package_name, false) {
                    Ok(true) => CtlResponse::ok(serde_json::json!({ "package_name": package_name, "enabled": false })),
                    Ok(false) => CtlResponse::err(format!("module not found: {package_name}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ModuleDisableAll => {
                let guard = self.inner.lock().unwrap();
                match guard.db.disable_all_modules() {
                    Ok(count) => CtlResponse::ok(serde_json::json!({ "disabled_count": count })),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ModuleRescan => {
                let count = self.rescan_modules();
                CtlResponse::ok(serde_json::json!({ "discovered": count }))
            }
            CtlRequest::ScopeList {
                module_pkg,
                user_id,
            } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.list_scope(&module_pkg, user_id) {
                    Ok(list) => CtlResponse::ok(list),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ScopeAdd {
                module_pkg,
                targets,
            } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.add_scope(&module_pkg, &targets) {
                    Ok(true) => CtlResponse::ok_empty(),
                    Ok(false) => CtlResponse::err(format!("module not found: {module_pkg}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ScopeRemove {
                module_pkg,
                targets,
            } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.remove_scope(&module_pkg, &targets) {
                    Ok(true) => CtlResponse::ok_empty(),
                    Ok(false) => CtlResponse::err(format!("module not found: {module_pkg}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ScopeSet {
                module_pkg,
                targets,
            } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.set_scope(&module_pkg, &targets) {
                    Ok(true) => CtlResponse::ok_empty(),
                    Ok(false) => CtlResponse::err(format!("module not found: {module_pkg}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ScopeClear { module_pkg } => {
                let guard = self.inner.lock().unwrap();
                match guard.db.clear_scope(&module_pkg) {
                    Ok(true) => CtlResponse::ok_empty(),
                    Ok(false) => CtlResponse::err(format!("module not found: {module_pkg}")),
                    Err(e) => CtlResponse::err(e.to_string()),
                }
            }
            CtlRequest::ScopeTargets {
                include_system,
                user_id,
            } => {
                let mut apps = scan_installed_packages(user_id);
                if !include_system {
                    apps.retain(|a| !a.is_system || a.package_name == "android");
                }
                CtlResponse::ok(apps)
            }
            CtlRequest::HookDebugEnable => {
                let mut guard = self.inner.lock().unwrap();
                guard.settings.hook_debug_enabled = true;
                let s = guard.settings.clone();
                let _ = guard.db.save_settings(&s);
                CtlResponse::ok(serde_json::json!({ "hook_debug_enabled": true }))
            }
            CtlRequest::HookDebugDisable => {
                let mut guard = self.inner.lock().unwrap();
                guard.settings.hook_debug_enabled = false;
                let s = guard.settings.clone();
                let _ = guard.db.save_settings(&s);
                CtlResponse::ok(serde_json::json!({ "hook_debug_enabled": false }))
            }
            CtlRequest::HookDebugDump => {
                let guard = self.inner.lock().unwrap();
                let items: Vec<&HookDebugEntry> = guard.hook_debug.iter().collect();
                CtlResponse::ok(items)
            }
            CtlRequest::LogsTail { limit } => {
                let guard = self.inner.lock().unwrap();
                let skip = guard.logs.len().saturating_sub(limit);
                let items: Vec<&LogEntry> = guard.logs.iter().skip(skip).collect();
                CtlResponse::ok(items)
            }
            CtlRequest::LogsClear => {
                let mut guard = self.inner.lock().unwrap();
                guard.logs.clear();
                CtlResponse::ok_empty()
            }
            CtlRequest::SettingsGet => {
                let guard = self.inner.lock().unwrap();
                CtlResponse::ok(&guard.settings)
            }
            CtlRequest::SettingsUpdate {
                verbose_log,
                dex2oat_wrapper,
                enable_resources_hook,
                hide_from_non_scoped,
            } => {
                let mut guard = self.inner.lock().unwrap();
                if let Some(v) = verbose_log {
                    guard.settings.verbose_log = v;
                }
                if let Some(v) = dex2oat_wrapper {
                    guard.settings.dex2oat_wrapper = v;
                }
                if let Some(v) = enable_resources_hook {
                    guard.settings.enable_resources_hook = v;
                }
                if let Some(v) = hide_from_non_scoped {
                    guard.settings.hide_from_non_scoped = v;
                }
                let s = guard.settings.clone();
                if let Err(e) = guard.db.save_settings(&s) {
                    return CtlResponse::err(e.to_string());
                }
                CtlResponse::ok(s)
            }
        }
    }
}

fn preload_framework_assets(module_dir: &Path, cache: &mut MemfdCache) -> HashMap<String, Vec<u8>> {
    let mut dex_map = HashMap::new();
    for dex in [
        "framework-core.dex",
        "framework-api82.dex",
        "framework-api100.dex",
        "framework-api102.dex",
    ] {
        let p = module_dir.join(dex);
        if let Ok(bytes) = std::fs::read(&p) {
            let _ = cache.load_bytes(dex, &bytes);
            dex_map.insert(dex.to_string(), bytes);
        }
    }
    for abi in [
        TargetAbi::Arm64V8a,
        TargetAbi::ArmeabiV7a,
        TargetAbi::X86_64,
        TargetAbi::Riscv64,
    ] {
        let p = module_dir
            .join("lib")
            .join(abi.dir_name())
            .join("liblspd_bridge.so");
        if p.is_file() {
            let _ = cache.load_file(&format!("bridge:{}", abi.dir_name()), &p);
        }
    }
    dex_map
}

/// Encode SQLite `module_configs` raw BLOBs (Java `ObjectOutputStream` bytes) losslessly
/// into a tagged JSON envelope so Java `RemotePreferences` restores exact native types.
fn encode_jser_pref_map(map: &HashMap<String, Vec<u8>>) -> Option<String> {
    if map.is_empty() {
        return None;
    }
    let mut inner = serde_json::Map::new();
    for (k, v) in map {
        inner.insert(k.clone(), serde_json::Value::String(b64_encode(v)));
    }
    let mut outer = serde_json::Map::new();
    outer.insert("__lspn_jser__".to_string(), serde_json::Value::Object(inner));
    serde_json::to_string(&outer).ok()
}

fn b64_decode(input: &str) -> Option<Vec<u8>> {
    fn val(b: u8) -> Option<u8> {
        match b {
            b'A'..=b'Z' => Some(b - b'A'),
            b'a'..=b'z' => Some(b - b'a' + 26),
            b'0'..=b'9' => Some(b - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if bytes.is_empty() {
        return Some(Vec::new());
    }
    let mut out = Vec::with_capacity(bytes.len() * 3 / 4);
    for chunk in bytes.chunks(4) {
        if chunk.len() < 2 {
            return None;
        }
        let a = val(chunk[0])?;
        let b = val(chunk[1])?;
        out.push((a << 2) | (b >> 4));
        if chunk.len() > 2 && chunk[2] != b'=' {
            let c = val(chunk[2])?;
            out.push((b << 4) | (c >> 2));
            if chunk.len() > 3 && chunk[3] != b'=' {
                let d = val(chunk[3])?;
                out.push((c << 6) | d);
            }
        }
    }
    Some(out)
}

fn b64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    for chunk in input.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}

/// Label a file or directory with `u:object_r:lsposed_file:s0` (`mlstrustedobject` in `sepolicy.rule`)
/// so Binder FD handoffs (`openRemoteFile`, `LogsOpenFd`) pass enforcing SELinux across all app domains.
#[cfg(target_os = "android")]
pub fn label_lsposed_file_path(path: &Path) {
    use std::os::unix::ffi::OsStrExt;
    const ATTR: &[u8] = b"security.selinux\0";
    const CTX: &[u8] = b"u:object_r:lsposed_file:s0\0";
    let mut bytes = path.as_os_str().as_bytes().to_vec();
    bytes.push(0);
    unsafe {
        libc::setxattr(
            bytes.as_ptr() as *const libc::c_char,
            ATTR.as_ptr() as *const libc::c_char,
            CTX.as_ptr() as *const libc::c_void,
            CTX.len(),
            0,
        );
    }
}

#[cfg(not(target_os = "android"))]
pub fn label_lsposed_file_path(_path: &Path) {}

#[cfg(target_os = "android")]
pub fn label_lsposed_file_fd(fd: std::os::unix::io::RawFd) {
    const ATTR: &[u8] = b"security.selinux\0";
    const CTX: &[u8] = b"u:object_r:lsposed_file:s0\0";
    unsafe {
        libc::fsetxattr(
            fd,
            ATTR.as_ptr() as *const libc::c_char,
            CTX.as_ptr() as *const libc::c_void,
            CTX.len(),
            0,
        );
    }
}

#[cfg(not(target_os = "android"))]
pub fn label_lsposed_file_fd(_fd: i32) {}

/// Official LSPosed parity (`ManagerService.ensureWebViewPermission`):
/// WebView's Chromium browser process (running inside parasitic `com.android.shell`, UID 2000)
/// creates unlinked shared-memory temp files (`.com.google.Chrome.XXXXXX`) in its credential-
/// protected cache directory `/data/user/0/com.android.shell/cache` and passes their FDs to
/// `sandboxed_process0` (`u:r:isolated_app:s0:c512,c768`).
/// Because `shell_data_file` is NOT an `mlstrustedobject`, `isolated_app` cannot use FDs
/// labeled `shell_data_file` and exits immediately, causing Chromium's `aw_browser_terminator`
/// to SIGKILL the manager! Labeling `/data/user/0/com.android.shell/cache` recursively with
/// `u:object_r:lsposed_file:s0` (`mlstrustedobject`) fixes WebView rendering permanently.
#[cfg(target_os = "android")]
pub fn ensure_webview_permissions() {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::fs::PermissionsExt;

    fn fix_recursive(path: &Path, depth: u8) {
        if depth > 8 {
            return;
        }
        label_lsposed_file_path(path);
        if let Ok(cpath) = CString::new(path.as_os_str().as_bytes()) {
            unsafe {
                let mut st: libc::stat = std::mem::zeroed();
                if libc::lstat(cpath.as_ptr(), &mut st) == 0 {
                    if st.st_uid != 2000 || st.st_gid != 2000 {
                        libc::lchown(cpath.as_ptr(), 2000, 2000);
                    }
                }
            }
        }
        if path.is_dir() {
            if let Ok(entries) = std::fs::read_dir(path) {
                for entry in entries.flatten() {
                    fix_recursive(&entry.path(), depth + 1);
                }
            }
        }
    }

    let cache_dir = Path::new("/data/user/0/com.android.shell/cache");
    if !cache_dir.exists() {
        let _ = std::fs::create_dir_all(cache_dir);
        let _ = std::fs::set_permissions(cache_dir, std::fs::Permissions::from_mode(0o2771));
    }
    if cache_dir.exists() {
        fix_recursive(cache_dir, 0);
    }
    let staged_dir = Path::new("/data/misc/lspd_ng");
    if staged_dir.exists() {
        label_lsposed_file_path(staged_dir);
        let staged_apk = staged_dir.join("manager.apk");
        if staged_apk.exists() {
            label_lsposed_file_path(&staged_apk);
        }
    }
}

#[cfg(not(target_os = "android"))]
pub fn ensure_webview_permissions() {}

/// Collect all Android `shared_prefs/*.xml` files for `module_pkg` as root:
///   - When the same `group_name` exists in both `{misc_path}/prefs/{pkg}` and
///     `/data/user/{uid}/{pkg}/shared_prefs`, always picks the NEWEST file by `mtime`
///     so newly saved settings in legacy API 82/93 modules never get shadowed by old copies.
///   - Returns `(base_xml_prefs, live_override_xml_prefs)` where `live_override_xml_prefs`
///     (`__lspn_rp_<group>.xml`) are only used as fallback if SQLite `module_configs` has no entry.
fn collect_module_prefs(
    module_pkg: &str,
    user_id: i32,
    misc_path: Option<&str>,
) -> (Vec<PreloadedPrefBlob>, Vec<PreloadedPrefBlob>) {
    let mut best_base: HashMap<String, (SystemTime, String)> = HashMap::new();
    let mut best_override: HashMap<String, (SystemTime, String)> = HashMap::new();
    let mut dirs = Vec::with_capacity(4);
    if let Some(mp) = misc_path {
        dirs.push(format!("{mp}/prefs/{module_pkg}"));
    }
    dirs.push(format!("/data/user/{user_id}/{module_pkg}/shared_prefs"));
    dirs.push(format!("/data/user_de/{user_id}/{module_pkg}/shared_prefs"));
    dirs.push(format!("/data/data/{module_pkg}/shared_prefs"));
    for dir_str in &dirs {
        let Ok(entries) = std::fs::read_dir(dir_str) else {
            continue;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let Some(fname) = path.file_name().and_then(|s| s.to_str()) else {
                continue;
            };
            if !fname.ends_with(".xml") {
                continue;
            }
            let mtime = match path.metadata() {
                Ok(meta) => {
                    if meta.len() > 512 * 1024 {
                        continue;
                    }
                    meta.modified().unwrap_or(UNIX_EPOCH)
                }
                Err(_) => UNIX_EPOCH,
            };
            let raw_group = fname.trim_end_matches(".xml");
            if let Some(ov_group) = raw_group.strip_prefix("__lspn_rp_") {
                let decoded_group = ov_group.replace("__SLASH__", "/").replace("__BSLASH__", "\\");
                let replace = best_override
                    .get(&decoded_group)
                    .map(|(prev_t, _)| mtime >= *prev_t)
                    .unwrap_or(true);
                if replace {
                    if let Ok(content) = std::fs::read_to_string(&path) {
                        best_override.insert(decoded_group, (mtime, content));
                    }
                }
                continue;
            }
            let group = raw_group.to_string();
            let replace = best_base
                .get(&group)
                .map(|(prev_t, _)| mtime > *prev_t)
                .unwrap_or(true);
            if replace {
                if let Ok(content) = std::fs::read_to_string(&path) {
                    best_base.insert(group, (mtime, content));
                }
            }
        }
    }
    let out = best_base
        .into_iter()
        .map(|(group_name, (_, content))| PreloadedPrefBlob { group_name, content })
        .collect();
    let overrides = best_override
        .into_iter()
        .map(|(group_name, (_, content))| PreloadedPrefBlob { group_name, content })
        .collect();
    (out, overrides)
}

fn read_prop(name: &str) -> String {
    std::process::Command::new("/system/bin/getprop")
        .arg(name)
        .output()
        .ok()
        .and_then(|o| String::from_utf8(o.stdout).ok())
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

fn read_self_rss_kb() -> u64 {
    let Ok(status) = std::fs::read_to_string("/proc/self/status") else {
        return 0;
    };
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("VmRSS:") {
            if let Some(num) = rest.split_whitespace().next() {
                if let Ok(kb) = num.parse::<u64>() {
                    return kb;
                }
            }
        }
    }
    0
}
