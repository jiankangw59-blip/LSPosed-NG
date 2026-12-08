//! Core daemon state, scope evaluator, memfd asset manager, and control dispatcher.

use crate::apk_scanner::{
    extract_apk_dex_blobs, inspect_module_apk, scan_installed_packages, scan_xposed_modules,
    ParsedModuleMeta,
};
use crate::db::ConfigDb;
use crate::memfd::MemfdCache;
use lspd_protocol::{
    api_flags, CtlRequest, CtlResponse, DaemonSettings, DaemonStatus, HookDebugEntry,
    InjectedModuleDescriptor, LogEntry, ModuleSummary, TargetAbi, ZygiskCheckReply,
    ZygiskCheckRequest, FRAMEWORK_API_VERSION, FRAMEWORK_NAME, FRAMEWORK_VERSION,
    FRAMEWORK_VERSION_CODE,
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
    pub inner: Mutex<InnerState>,
}

pub struct InnerState {
    pub db: ConfigDb,
    pub settings: DaemonSettings,
    pub memfd: MemfdCache,
    pub fw_dex_bytes: HashMap<String, Vec<u8>>,
    pub module_dex_cache: HashMap<String, Vec<Vec<u8>>>,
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

        let state = Self {
            started_at: Instant::now(),
            socket_path,
            db_path,
            module_dir,
            data_dir,
            shutdown: AtomicBool::new(false),
            active_injections: AtomicU64::new(0),
            skipped_non_scoped: AtomicU64::new(0),
            inner: Mutex::new(InnerState {
                db,
                settings,
                memfd,
                fw_dex_bytes,
                module_dex_cache: HashMap::new(),
                module_meta: HashMap::new(),
                logs: VecDeque::with_capacity(MAX_LOG_ENTRIES),
                hook_debug: VecDeque::with_capacity(256),
            }),
        };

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
            // Warm memfd cache for enabled modules only (saves memory for disabled modules)
            if let Ok(Some(row)) = guard.db.get_module(&meta.package_name) {
                if row.enabled {
                    let key = format!("mod:{}", meta.package_name);
                    let _ = guard.memfd.load_file(&key, Path::new(&meta.apk_path));
                }
            }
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
            Err(_) => {
                self.skipped_non_scoped.fetch_add(1, Ordering::Relaxed);
                return (ZygiskCheckReply::skip(), Vec::new());
            }
        };

        if matched.is_empty() {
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

        // Collect module metadata and determine exact API layers needed (82 vs 100–102)
        let mut resolved = Vec::with_capacity(matched.len());
        for row in matched {
            let meta = guard
                .module_meta
                .get(&row.module_pkg_name)
                .cloned()
                .or_else(|| inspect_module_apk(&row.module_pkg_name, Path::new(&row.apk_path)));

            let (api_ver, mod_flags, init_classes) = if let Some(m) = meta {
                let mut mf = 0u16;
                if m.static_scope {
                    mf |= 1 << 0;
                }
                if m.supports_hot_reload {
                    mf |= 1 << 1;
                }
                (m.api_version, mf, m.init_classes.join("\n"))
            } else {
                (82, 0, String::new())
            };

            if api_ver >= 101 {
                flags |= api_flags::NEED_API_102;
            } else if api_ver == 100 {
                flags |= api_flags::NEED_API_100;
            } else {
                flags |= api_flags::NEED_API_82;
            }
            resolved.push((row, api_ver, mod_flags, init_classes));
        }

        let core_dex = guard
            .fw_dex_bytes
            .get("framework-core.dex")
            .cloned()
            .unwrap_or_default();
        let api82_dex = if (flags & api_flags::NEED_API_82) != 0 {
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

        let mut descriptors = Vec::with_capacity(resolved.len());
        for (row, api_version, mod_flags, init_classes) in resolved {
            let dex_blobs = if let Some(cached) = guard.module_dex_cache.get(&row.module_pkg_name) {
                cached.clone()
            } else {
                let extracted = extract_apk_dex_blobs(Path::new(&row.apk_path));
                guard
                    .module_dex_cache
                    .insert(row.module_pkg_name.clone(), extracted.clone());
                extracted
            };
            descriptors.push(InjectedModuleDescriptor {
                api_version,
                flags: mod_flags,
                package_name: row.module_pkg_name,
                apk_path: row.apk_path,
                init_classes,
                dex_blobs,
            });
        }

        (
            ZygiskCheckReply {
                inject: true,
                api_flags: flags,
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
        let map = guard
            .db
            .get_remote_prefs(module_pkg, user_id, group)
            .unwrap_or_default();
        // Encode as JSON map of key -> base64/utf8 string for simple Java deserialization
        let mut json_map = serde_json::Map::new();
        for (k, v) in map {
            json_map.insert(k, serde_json::Value::String(String::from_utf8_lossy(&v).into_owned()));
        }
        serde_json::to_vec(&json_map).unwrap_or_else(|_| b"{}".to_vec())
    }

    pub fn remote_files_dir(&self, module_pkg: &str) -> PathBuf {
        // Sanitize package name against path traversal
        let safe: String = module_pkg
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || *c == '.' || *c == '_')
            .collect();
        self.data_dir.join("remote").join(safe).join("files")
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
                let mut guard = self.inner.lock().unwrap();
                match guard.db.set_module_enabled(&package_name, true) {
                    Ok(true) => {
                        if let Ok(Some(row)) = guard.db.get_module(&package_name) {
                            let key = format!("mod:{package_name}");
                            let _ = guard.memfd.load_file(&key, Path::new(&row.apk_path));
                        }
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
