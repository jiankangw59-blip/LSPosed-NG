//! Pure-Rust Android package & Xposed module APK scanner (zero Binder / zero app_process!).

use lspd_protocol::AppTargetInfo;
use std::collections::HashMap;
use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};
use zip::ZipArchive;

#[derive(Debug, Clone)]
pub struct ParsedModuleMeta {
    pub package_name: String,
    pub apk_path: String,
    /// 82 for Legacy Xposed API; 100, 101, or 102 for Modern libxposed API.
    pub api_version: u16,
    pub min_api_version: u16,
    pub static_scope: bool,
    pub supports_hot_reload: bool,
    pub protective_exception_mode: bool,
    pub description: String,
    pub init_classes: Vec<String>,
    pub native_libs: Vec<String>,
    pub default_scope: Vec<String>,
}

/// Inspect a single APK file and determine whether it is a Modern (API 100–102)
/// or Legacy (API 82) Xposed module.
pub fn inspect_module_apk(package_name: &str, apk_path: &Path) -> Option<ParsedModuleMeta> {
    let file = File::open(apk_path).ok()?;
    let mut zip = ZipArchive::new(file).ok()?;

    // 1. Check Modern Xposed API (100 / 101 / 102): META-INF/xposed/module.prop + java_init.list
    if let Some(prop_text) = read_zip_text(&mut zip, "META-INF/xposed/module.prop") {
        let props = parse_properties(&prop_text);
        let min_api = props
            .get("minApiVersion")
            .and_then(|v| v.parse::<u16>().ok())
            .unwrap_or(100);
        let target_api = props
            .get("targetApiVersion")
            .and_then(|v| v.parse::<u16>().ok())
            .unwrap_or(min_api.max(100));
        let static_scope = props
            .get("staticScope")
            .map(|v| v.eq_ignore_ascii_case("true") || v == "1")
            .unwrap_or(false);
        let supports_hot_reload = props
            .get("hotReload")
            .or_else(|| props.get("autoHotReload"))
            .map(|v| v.eq_ignore_ascii_case("true") || v == "1")
            .unwrap_or(target_api >= 102);
        let protective_exception_mode = props
            .get("exceptionMode")
            .map(|v| v.eq_ignore_ascii_case("protective"))
            .unwrap_or(false);
        let description = props.get("description").cloned().unwrap_or_default();

        let init_classes = read_zip_text(&mut zip, "META-INF/xposed/java_init.list")
            .map(|t| parse_lines(&t))
            .unwrap_or_default();
        let native_libs = read_zip_text(&mut zip, "META-INF/xposed/native_init.list")
            .map(|t| parse_lines(&t))
            .unwrap_or_default();
        let default_scope = read_zip_text(&mut zip, "META-INF/xposed/scope.list")
            .map(|t| parse_lines(&t))
            .unwrap_or_default();

        if !init_classes.is_empty() || !native_libs.is_empty() {
            return Some(ParsedModuleMeta {
                package_name: package_name.to_string(),
                apk_path: apk_path.to_string_lossy().into_owned(),
                api_version: target_api.clamp(100, 102),
                min_api_version: min_api,
                static_scope,
                supports_hot_reload,
                protective_exception_mode,
                description,
                init_classes,
                native_libs,
                default_scope,
            });
        }
    }

    // 2. Fallback: Check Legacy Xposed API 82 (assets/xposed_init)
    if let Some(init_text) = read_zip_text(&mut zip, "assets/xposed_init") {
        let init_classes = parse_lines(&init_text);
        if !init_classes.is_empty() {
            let default_scope = read_zip_text(&mut zip, "assets/xposed_scope")
                .map(|t| parse_lines(&t))
                .unwrap_or_default();
            return Some(ParsedModuleMeta {
                package_name: package_name.to_string(),
                apk_path: apk_path.to_string_lossy().into_owned(),
                api_version: 82,
                min_api_version: 82,
                static_scope: false,
                supports_hot_reload: false,
                protective_exception_mode: false,
                description: String::new(),
                init_classes,
                native_libs: Vec::new(),
                default_scope,
            });
        }
    }

    None
}

/// Extract all top-level `classes*.dex` entries from a module APK for pure
/// in-memory `InMemoryDexClassLoader` injection (skipping res/assets bloat).
pub fn extract_apk_dex_blobs(apk_path: &Path) -> Vec<Vec<u8>> {
    let Ok(file) = File::open(apk_path) else {
        return Vec::new();
    };
    let Ok(mut zip) = ZipArchive::new(file) else {
        return Vec::new();
    };
    let mut names = Vec::new();
    for i in 0..zip.len() {
        if let Ok(entry) = zip.by_index(i) {
            let name = entry.name().to_string();
            if name.starts_with("classes") && name.ends_with(".dex") && !name.contains('/') {
                names.push(name);
            }
        }
    }
    names.sort();
    let mut blobs = Vec::with_capacity(names.len());
    for name in names {
        if let Ok(mut entry) = zip.by_name(&name) {
            let mut buf = Vec::with_capacity(entry.size() as usize);
            if entry.read_to_end(&mut buf).is_ok() && !buf.is_empty() {
                blobs.push(buf);
            }
        }
    }
    blobs
}

/// Parse `/data/system/packages.list` and resolve APK paths under `/data/app` and system partitions.
pub fn scan_installed_packages(user_id: i32) -> Vec<AppTargetInfo> {
    let mut apk_map = HashMap::<String, String>::new();
    collect_base_apks(Path::new("/data/app"), &mut apk_map, 3);

    let mut out = Vec::new();
    // Always include system_server pseudo-target ("android")
    out.push(AppTargetInfo {
        package_name: "android".to_string(),
        uid: 1000,
        user_id,
        is_system: true,
        apk_path: "/system/framework/framework-res.apk".to_string(),
    });

    if let Ok(content) = std::fs::read_to_string("/data/system/packages.list") {
        for line in content.lines() {
            let parts: Vec<&str> = line.split_whitespace().collect();
            if parts.len() < 4 {
                continue;
            }
            let pkg = parts[0];
            if pkg == "android" {
                continue;
            }
            let uid = parts[1].parse::<u32>().unwrap_or(0);
            let seinfo = parts.get(4).copied().unwrap_or("");
            let is_system = uid < 10000
                || seinfo.contains("platform")
                || seinfo.contains("privapp")
                || !apk_map.contains_key(pkg);
            let apk_path = apk_map.get(pkg).cloned().unwrap_or_default();
            out.push(AppTargetInfo {
                package_name: pkg.to_string(),
                uid,
                user_id,
                is_system,
                apk_path,
            });
        }
    }

    out.sort_by(|a, b| a.package_name.cmp(&b.package_name));
    out
}

/// Discover all Xposed modules (API 82 and API 100–102) installed under `/data/app`.
pub fn scan_xposed_modules() -> Vec<ParsedModuleMeta> {
    let mut apk_map = HashMap::<String, String>::new();
    collect_base_apks(Path::new("/data/app"), &mut apk_map, 3);

    let mut modules = Vec::new();
    for (pkg, apk_path) in apk_map {
        if let Some(meta) = inspect_module_apk(&pkg, Path::new(&apk_path)) {
            modules.push(meta);
        }
    }
    modules.sort_by(|a, b| a.package_name.cmp(&b.package_name));
    modules
}

/// Walk `/data/app` (handles both Android 9–10 `/data/app/<pkg>-<hash>/base.apk`
/// and Android 11+ `/data/app/~~<rand>/<pkg>-<rand>/base.apk`).
fn collect_base_apks(dir: &Path, out: &mut HashMap<String, String>, depth: usize) {
    if depth == 0 {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path: PathBuf = entry.path();
        if !path.is_dir() {
            continue;
        }
        let base_apk = path.join("base.apk");
        if base_apk.is_file() {
            if let Some(folder_name) = path.file_name().and_then(|s| s.to_str()) {
                if let Some(pkg) = extract_pkg_from_data_app_dir(folder_name) {
                    out.insert(pkg, base_apk.to_string_lossy().into_owned());
                }
            }
        } else {
            collect_base_apks(&path, out, depth - 1);
        }
    }
}

fn extract_pkg_from_data_app_dir(folder: &str) -> Option<String> {
    let pkg = folder.split('-').next()?;
    if pkg.contains('.') && !pkg.starts_with("~~") {
        Some(pkg.to_string())
    } else {
        None
    }
}

fn read_zip_text(zip: &mut ZipArchive<File>, name: &str) -> Option<String> {
    let mut entry = zip.by_name(name).ok()?;
    let mut s = String::new();
    entry.read_to_string(&mut s).ok()?;
    Some(s)
}

fn parse_properties(text: &str) -> HashMap<String, String> {
    let mut map = HashMap::new();
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if let Some((k, v)) = trimmed.split_once('=') {
            map.insert(k.trim().to_string(), v.trim().to_string());
        }
    }
    map
}

fn parse_lines(text: &str) -> Vec<String> {
    text.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(ToString::to_string)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_data_app_folder_name() {
        assert_eq!(
            extract_pkg_from_data_app_dir("io.example.module-AbCdEf1234=="),
            Some("io.example.module".into())
        );
        assert_eq!(extract_pkg_from_data_app_dir("~~randomHash=="), None);
    }

    #[test]
    fn parses_module_properties() {
        let p = parse_properties("minApiVersion=101\ntargetApiVersion=102\nstaticScope=true\n");
        assert_eq!(p.get("targetApiVersion").map(String::as_str), Some("102"));
        assert_eq!(p.get("staticScope").map(String::as_str), Some("true"));
    }
}
