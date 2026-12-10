//! Wire protocol shared between Rust `lspd`, Rust `lspctl`, C++ Zygisk loader,
//! and the Java `IpcBridge`.

use serde::{Deserialize, Serialize};
use std::io;

/// 4-byte ASCII magic: "LSPN" (LSPosed-NG)
pub const FRAME_MAGIC: u32 = 0x4C53_504E;
pub const PROTOCOL_VERSION: u16 = 1;
pub const MAX_FRAME_PAYLOAD: usize = 96 * 1024 * 1024;
pub const FRAME_HEADER_LEN: usize = 16;

/// Default runtime Unix Domain Socket path (created by `lspd`).
pub const DEFAULT_SOCKET_PATH: &str = "/data/adb/lspd/run/lspd.sock";
/// Default SQLite database path (100% compatible with LSPosed v1.x / v2.x).
pub const DEFAULT_DB_PATH: &str = "/data/adb/lspd/config/modules_config.db";
/// Default module installation directory.
pub const DEFAULT_MODULE_DIR: &str = "/data/adb/modules/zygisk_lsposed";
/// Default remote files & prefs base directory.
pub const DEFAULT_DATA_DIR: &str = "/data/adb/lspd";

/// Framework metadata constants (parity with LSPosed v2.2.2-7962 / API 102).
pub const FRAMEWORK_NAME: &str = "LSPosed-NG";
pub const FRAMEWORK_VERSION: &str = "3.0.0-ng";
pub const FRAMEWORK_VERSION_CODE: u64 = 8000;
pub const FRAMEWORK_API_VERSION: u32 = 102;

/// Binary protocol opcodes (mirrored in `native/common/ipc_protocol.h`).
#[repr(u16)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OpCode {
    ZygiskCheckApp = 0x0001,
    ZygiskCheckAppReply = 0x0002,
    Dex2OatQuery = 0x0003,
    Dex2OatReply = 0x0004,
    ModuleLog = 0x0005,
    RemotePrefsGet = 0x0006,
    RemoteFileList = 0x0007,
    RemoteFileOpen = 0x0008,
    HookDebugRecord = 0x0009,
    RemotePrefsSet = 0x000A,
    RemotePrefsDelete = 0x000B,
    RemoteFileOpenRw = 0x000C,
    RemoteFileDelete = 0x000D,
    LogsOpenFd = 0x000E,
    ManagerOp = 0x000F,
    CtlRequest = 0x0100,
    CtlResponse = 0x0101,
    Error = 0xFFFF,
}

impl OpCode {
    pub fn from_u16(v: u16) -> Option<Self> {
        match v {
            0x0001 => Some(Self::ZygiskCheckApp),
            0x0002 => Some(Self::ZygiskCheckAppReply),
            0x0003 => Some(Self::Dex2OatQuery),
            0x0004 => Some(Self::Dex2OatReply),
            0x0005 => Some(Self::ModuleLog),
            0x0006 => Some(Self::RemotePrefsGet),
            0x0007 => Some(Self::RemoteFileList),
            0x0008 => Some(Self::RemoteFileOpen),
            0x0009 => Some(Self::HookDebugRecord),
            0x000A => Some(Self::RemotePrefsSet),
            0x000B => Some(Self::RemotePrefsDelete),
            0x000C => Some(Self::RemoteFileOpenRw),
            0x000D => Some(Self::RemoteFileDelete),
            0x000E => Some(Self::LogsOpenFd),
            0x000F => Some(Self::ManagerOp),
            0x0100 => Some(Self::CtlRequest),
            0x0101 => Some(Self::CtlResponse),
            0xFFFF => Some(Self::Error),
            _ => None,
        }
    }
}

/// Bitflags for `ZygiskCheckReply::api_flags` (on-demand Java framework loading).
pub mod api_flags {
    pub const NEED_API_82: u8 = 1 << 0;
    pub const NEED_API_102: u8 = 1 << 1;
    pub const HOOK_DEBUG: u8 = 1 << 2;
    pub const VERBOSE_LOG: u8 = 1 << 3;
    pub const ENABLE_RESOURCES_HOOK: u8 = 1 << 4;
    pub const NEED_API_100: u8 = 1 << 5;
    pub const IS_SELF_MODULE: u8 = 1 << 6;
    pub const IS_PARASITIC_HOST: u8 = 1 << 7;
}

/// Target ABI enum matching `native/common/ipc_protocol.h`.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TargetAbi {
    Arm64V8a = 0,
    ArmeabiV7a = 1,
    X86_64 = 2,
    Riscv64 = 3,
}

impl TargetAbi {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::ArmeabiV7a,
            2 => Self::X86_64,
            3 => Self::Riscv64,
            _ => Self::Arm64V8a,
        }
    }

    pub fn dir_name(self) -> &'static str {
        match self {
            Self::Arm64V8a => "arm64-v8a",
            Self::ArmeabiV7a => "armeabi-v7a",
            Self::X86_64 => "x86_64",
            Self::Riscv64 => "riscv64",
        }
    }
}

/// Fixed 16-byte binary frame header.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameHeader {
    pub magic: u32,
    pub version: u16,
    pub opcode: u16,
    pub payload_len: u32,
    pub fd_count: u32,
}

impl FrameHeader {
    pub fn new(opcode: OpCode, payload_len: usize, fd_count: usize) -> Self {
        Self {
            magic: FRAME_MAGIC,
            version: PROTOCOL_VERSION,
            opcode: opcode as u16,
            payload_len: payload_len as u32,
            fd_count: fd_count as u32,
        }
    }

    pub fn to_bytes(&self) -> [u8; FRAME_HEADER_LEN] {
        let mut buf = [0u8; FRAME_HEADER_LEN];
        buf[0..4].copy_from_slice(&self.magic.to_le_bytes());
        buf[4..6].copy_from_slice(&self.version.to_le_bytes());
        buf[6..8].copy_from_slice(&self.opcode.to_le_bytes());
        buf[8..12].copy_from_slice(&self.payload_len.to_le_bytes());
        buf[12..16].copy_from_slice(&self.fd_count.to_le_bytes());
        buf
    }

    pub fn from_bytes(buf: &[u8; FRAME_HEADER_LEN]) -> io::Result<Self> {
        let magic = u32::from_le_bytes([buf[0], buf[1], buf[2], buf[3]]);
        if magic != FRAME_MAGIC {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("bad frame magic: 0x{magic:08x}"),
            ));
        }
        let version = u16::from_le_bytes([buf[4], buf[5]]);
        if version != PROTOCOL_VERSION {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("unsupported protocol version: {version}"),
            ));
        }
        let opcode = u16::from_le_bytes([buf[6], buf[7]]);
        let payload_len = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        if (payload_len as usize) > MAX_FRAME_PAYLOAD {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("payload too large: {payload_len}"),
            ));
        }
        let fd_count = u32::from_le_bytes([buf[12], buf[13], buf[14], buf[15]]);
        Ok(Self {
            magic,
            version,
            opcode,
            payload_len,
            fd_count,
        })
    }
}

/// Binary Zygisk check request sent from `preAppSpecialize` / `preServerSpecialize`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZygiskCheckRequest {
    pub uid: u32,
    pub pid: u32,
    pub abi: TargetAbi,
    pub is_system_server: bool,
    pub package_name: String,
    pub process_name: String,
}

impl ZygiskCheckRequest {
    pub fn encode(&self) -> Vec<u8> {
        let pkg = self.package_name.as_bytes();
        let proc_name = self.process_name.as_bytes();
        let mut out = Vec::with_capacity(16 + pkg.len() + proc_name.len());
        out.extend_from_slice(&self.uid.to_le_bytes());
        out.extend_from_slice(&self.pid.to_le_bytes());
        out.push(self.abi as u8);
        out.push(u8::from(self.is_system_server));
        out.extend_from_slice(&(pkg.len() as u16).to_le_bytes());
        out.extend_from_slice(&(proc_name.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes()); // reserved
        out.extend_from_slice(pkg);
        out.extend_from_slice(proc_name);
        out
    }

    pub fn decode(buf: &[u8]) -> io::Result<Self> {
        if buf.len() < 16 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "zygisk check request truncated",
            ));
        }
        let uid = u32::from_le_bytes([buf[0], buf[1], buf[2], buf[3]]);
        let pid = u32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let abi = TargetAbi::from_u8(buf[8]);
        let is_system_server = buf[9] != 0;
        let pkg_len = u16::from_le_bytes([buf[10], buf[11]]) as usize;
        let proc_len = u16::from_le_bytes([buf[12], buf[13]]) as usize;
        if buf.len() < 16 + pkg_len + proc_len {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "zygisk check string payload truncated",
            ));
        }
        let package_name = String::from_utf8_lossy(&buf[16..16 + pkg_len]).into_owned();
        let process_name =
            String::from_utf8_lossy(&buf[16 + pkg_len..16 + pkg_len + proc_len]).into_owned();
        Ok(Self {
            uid,
            pid,
            abi,
            is_system_server,
            package_name,
            process_name,
        })
    }
}

/// Preloaded preference entry (pref group name -> raw Android SharedPreferences XML or JSON).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreloadedPrefBlob {
    pub group_name: String,
    /// Raw Android `shared_prefs/<group>.xml` content (or JSON fallback from SQLite `module_configs`).
    pub content: String,
}

/// Compact module payload sent inside `ZygiskCheckReply` (zero SCM_RIGHTS needed!).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InjectedModuleDescriptor {
    /// 82 for Legacy Xposed API, 100/101/102 for Modern libxposed API.
    pub api_version: u16,
    /// Bit 0 = static_scope, Bit 1 = supports_hot_reload, Bit 2 = protective_exception_mode.
    pub flags: u16,
    pub package_name: String,
    pub apk_path: String,
    /// Newline-separated init entry classes (`xposed_init` or `META-INF/xposed/java_init.list`).
    pub init_classes: String,
    /// Newline-separated native init `.so` names (`META-INF/xposed/native_init.list`).
    pub native_libs: String,
    /// Optional extracted raw `classes*.dex` blobs (fallback if PathClassLoader cannot read APK).
    pub dex_blobs: Vec<Vec<u8>>,
    /// Preloaded preferences (from module `shared_prefs/*.xml` + SQLite `module_configs`).
    pub prefs: Vec<PreloadedPrefBlob>,
}

/// Binary Zygisk check reply returned by Rust `lspd`.
/// Carries framework DEXes + module DEX blobs inline so Android 10-17 SELinux
/// NEVER strips cross-domain `SCM_RIGHTS` FDs.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ZygiskCheckReply {
    /// `false` => immediately unload via `DLCLOSE_MODULE_LIBRARY` (zero residue).
    pub inject: bool,
    pub api_flags: u8,
    pub bridge_tx_code: u32,
    pub bridge_token_seed: u32,
    pub core_dex: Vec<u8>,
    pub api82_dex: Vec<u8>,
    pub api100_dex: Vec<u8>,
    pub api102_dex: Vec<u8>,
    pub modules: Vec<InjectedModuleDescriptor>,
}

impl ZygiskCheckReply {
    pub fn skip() -> Self {
        Self {
            inject: false,
            api_flags: 0,
            bridge_tx_code: 0,
            bridge_token_seed: 0,
            core_dex: Vec::new(),
            api82_dex: Vec::new(),
            api100_dex: Vec::new(),
            api102_dex: Vec::new(),
            modules: Vec::new(),
        }
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(
            32 + self.core_dex.len()
                + self.api82_dex.len()
                + self.api100_dex.len()
                + self.api102_dex.len()
                + self.modules.len() * 128,
        );
        out.push(u8::from(self.inject));
        out.push(self.api_flags);
        out.extend_from_slice(&(self.modules.len() as u16).to_le_bytes());
        out.extend_from_slice(&self.bridge_tx_code.to_le_bytes());
        out.extend_from_slice(&self.bridge_token_seed.to_le_bytes());
        out.extend_from_slice(&(self.core_dex.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.api82_dex.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.api100_dex.len() as u32).to_le_bytes());
        out.extend_from_slice(&(self.api102_dex.len() as u32).to_le_bytes());
        out.extend_from_slice(&self.core_dex);
        out.extend_from_slice(&self.api82_dex);
        out.extend_from_slice(&self.api100_dex);
        out.extend_from_slice(&self.api102_dex);

        for m in &self.modules {
            let pkg = m.package_name.as_bytes();
            let apk = m.apk_path.as_bytes();
            let init = m.init_classes.as_bytes();
            let nlibs = m.native_libs.as_bytes();
            out.extend_from_slice(&m.api_version.to_le_bytes());
            out.extend_from_slice(&m.flags.to_le_bytes());
            out.extend_from_slice(&(m.dex_blobs.len() as u16).to_le_bytes());
            out.extend_from_slice(&(m.prefs.len() as u16).to_le_bytes());
            out.extend_from_slice(&(pkg.len() as u16).to_le_bytes());
            out.extend_from_slice(&(apk.len() as u16).to_le_bytes());
            out.extend_from_slice(&(init.len() as u16).to_le_bytes());
            out.extend_from_slice(&(nlibs.len() as u16).to_le_bytes());
            out.extend_from_slice(pkg);
            out.extend_from_slice(apk);
            out.extend_from_slice(init);
            out.extend_from_slice(nlibs);
            for dex in &m.dex_blobs {
                out.extend_from_slice(&(dex.len() as u32).to_le_bytes());
                out.extend_from_slice(dex);
            }
            for pref in &m.prefs {
                let g = pref.group_name.as_bytes();
                let c = pref.content.as_bytes();
                out.extend_from_slice(&(g.len() as u16).to_le_bytes());
                out.extend_from_slice(&(c.len() as u32).to_le_bytes());
                out.extend_from_slice(g);
                out.extend_from_slice(c);
            }
        }
        out
    }

    pub fn decode(buf: &[u8]) -> io::Result<Self> {
        if buf.len() < 28 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "zygisk reply header truncated",
            ));
        }
        let inject = buf[0] != 0;
        let api_flags = buf[1];
        let mod_count = u16::from_le_bytes([buf[2], buf[3]]) as usize;
        let bridge_tx_code = u32::from_le_bytes([buf[4], buf[5], buf[6], buf[7]]);
        let bridge_token_seed = u32::from_le_bytes([buf[8], buf[9], buf[10], buf[11]]);
        let core_len = u32::from_le_bytes([buf[12], buf[13], buf[14], buf[15]]) as usize;
        let api82_len = u32::from_le_bytes([buf[16], buf[17], buf[18], buf[19]]) as usize;
        let api100_len = u32::from_le_bytes([buf[20], buf[21], buf[22], buf[23]]) as usize;
        let api102_len = u32::from_le_bytes([buf[24], buf[25], buf[26], buf[27]]) as usize;
        let mut pos = 28usize;

        let take_blob = |buf: &[u8], pos: &mut usize, len: usize| -> io::Result<Vec<u8>> {
            if buf.len() < *pos + len {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "blob truncated"));
            }
            let v = buf[*pos..*pos + len].to_vec();
            *pos += len;
            Ok(v)
        };

        let core_dex = take_blob(buf, &mut pos, core_len)?;
        let api82_dex = take_blob(buf, &mut pos, api82_len)?;
        let api100_dex = take_blob(buf, &mut pos, api100_len)?;
        let api102_dex = take_blob(buf, &mut pos, api102_len)?;

        let mut modules = Vec::with_capacity(mod_count);
        for _ in 0..mod_count {
            if buf.len() < pos + 16 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "module descriptor truncated",
                ));
            }
            let api_version = u16::from_le_bytes([buf[pos], buf[pos + 1]]);
            let flags = u16::from_le_bytes([buf[pos + 2], buf[pos + 3]]);
            let dex_count = u16::from_le_bytes([buf[pos + 4], buf[pos + 5]]) as usize;
            let pref_count = u16::from_le_bytes([buf[pos + 6], buf[pos + 7]]) as usize;
            let pkg_len = u16::from_le_bytes([buf[pos + 8], buf[pos + 9]]) as usize;
            let apk_len = u16::from_le_bytes([buf[pos + 10], buf[pos + 11]]) as usize;
            let init_len = u16::from_le_bytes([buf[pos + 12], buf[pos + 13]]) as usize;
            let nlibs_len = u16::from_le_bytes([buf[pos + 14], buf[pos + 15]]) as usize;
            pos += 16;
            if buf.len() < pos + pkg_len + apk_len + init_len + nlibs_len {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "module descriptor strings truncated",
                ));
            }
            let package_name = String::from_utf8_lossy(&buf[pos..pos + pkg_len]).into_owned();
            pos += pkg_len;
            let apk_path = String::from_utf8_lossy(&buf[pos..pos + apk_len]).into_owned();
            pos += apk_len;
            let init_classes = String::from_utf8_lossy(&buf[pos..pos + init_len]).into_owned();
            pos += init_len;
            let native_libs = String::from_utf8_lossy(&buf[pos..pos + nlibs_len]).into_owned();
            pos += nlibs_len;

            let mut dex_blobs = Vec::with_capacity(dex_count);
            for _ in 0..dex_count {
                if buf.len() < pos + 4 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "dex len truncated"));
                }
                let dlen =
                    u32::from_le_bytes([buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3]]) as usize;
                pos += 4;
                dex_blobs.push(take_blob(buf, &mut pos, dlen)?);
            }
            let mut prefs = Vec::with_capacity(pref_count);
            for _ in 0..pref_count {
                if buf.len() < pos + 6 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "pref hdr truncated"));
                }
                let glen = u16::from_le_bytes([buf[pos], buf[pos + 1]]) as usize;
                let clen =
                    u32::from_le_bytes([buf[pos + 2], buf[pos + 3], buf[pos + 4], buf[pos + 5]]) as usize;
                pos += 6;
                let gbytes = take_blob(buf, &mut pos, glen)?;
                let cbytes = take_blob(buf, &mut pos, clen)?;
                prefs.push(PreloadedPrefBlob {
                    group_name: String::from_utf8_lossy(&gbytes).into_owned(),
                    content: String::from_utf8_lossy(&cbytes).into_owned(),
                });
            }
            modules.push(InjectedModuleDescriptor {
                api_version,
                flags,
                package_name,
                apk_path,
                init_classes,
                native_libs,
                dex_blobs,
                prefs,
            });
        }
        Ok(Self {
            inject,
            api_flags,
            bridge_tx_code,
            bridge_token_seed,
            core_dex,
            api82_dex,
            api100_dex,
            api102_dex,
            modules,
        })
    }
}

/// JSON Control Requests sent by `lspctl` and KernelSU/APatch WebUI.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum CtlRequest {
    Status,
    Stop {
        #[serde(default)]
        emulated_soft_reboot: bool,
    },
    ModuleList {
        #[serde(default)]
        enabled_only: bool,
        #[serde(default)]
        disabled_only: bool,
    },
    ModuleShow {
        package_name: String,
    },
    ModuleEnable {
        package_name: String,
    },
    ModuleDisable {
        package_name: String,
    },
    ModuleDisableAll,
    ModuleRescan,
    ScopeList {
        module_pkg: String,
        #[serde(default)]
        user_id: Option<i32>,
    },
    ScopeAdd {
        module_pkg: String,
        targets: Vec<ScopeTarget>,
    },
    ScopeRemove {
        module_pkg: String,
        targets: Vec<ScopeTarget>,
    },
    ScopeSet {
        module_pkg: String,
        targets: Vec<ScopeTarget>,
    },
    ScopeClear {
        module_pkg: String,
    },
    ScopeTargets {
        #[serde(default)]
        include_system: bool,
        #[serde(default)]
        user_id: i32,
    },
    HookDebugEnable,
    HookDebugDisable,
    HookDebugDump,
    LogsTail {
        #[serde(default = "default_log_limit")]
        limit: usize,
    },
    LogsClear,
    SettingsGet,
    SettingsUpdate {
        verbose_log: Option<bool>,
        dex2oat_wrapper: Option<bool>,
        enable_resources_hook: Option<bool>,
        hide_from_non_scoped: Option<bool>,
    },
}

fn default_log_limit() -> usize {
    200
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq, Hash)]
pub struct ScopeTarget {
    pub app_pkg_name: String,
    #[serde(default)]
    pub user_id: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModuleSummary {
    pub mid: i64,
    pub package_name: String,
    pub apk_path: String,
    pub enabled: bool,
    pub api_version: u16,
    pub min_api_version: u16,
    pub description: String,
    pub init_classes: Vec<String>,
    pub default_scope: Vec<String>,
    pub scope_count: usize,
    pub static_scope: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppTargetInfo {
    pub package_name: String,
    pub uid: u32,
    pub user_id: i32,
    pub is_system: bool,
    pub apk_path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonSettings {
    pub verbose_log: bool,
    pub dex2oat_wrapper: bool,
    pub enable_resources_hook: bool,
    pub hide_from_non_scoped: bool,
    pub hook_debug_enabled: bool,
    #[serde(default)]
    pub log_to_daemon: bool,
    #[serde(default = "default_true")]
    pub status_notification: bool,
    #[serde(default)]
    pub dex_obfuscate: bool,
    #[serde(default)]
    pub api_protection: bool,
    #[serde(default = "default_true")]
    pub cli_enabled: bool,
    #[serde(default)]
    pub disable_safe_mode: bool,
    #[serde(default = "default_true")]
    pub force_show_icons: bool,
}

fn default_true() -> bool {
    true
}

impl Default for DaemonSettings {
    fn default() -> Self {
        Self {
            verbose_log: false,
            dex2oat_wrapper: true,
            enable_resources_hook: true,
            hide_from_non_scoped: true,
            hook_debug_enabled: false,
            log_to_daemon: false,
            status_notification: true,
            dex_obfuscate: false,
            api_protection: false,
            cli_enabled: true,
            disable_safe_mode: false,
            force_show_icons: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonStatus {
    pub framework_name: String,
    pub framework_version: String,
    pub framework_version_code: u64,
    pub api_version: u32,
    pub pid: u32,
    pub uptime_secs: u64,
    pub rss_kb: u64,
    pub total_modules: usize,
    pub enabled_modules: usize,
    pub active_injections: u64,
    pub skipped_non_scoped: u64,
    pub hook_debug_enabled: bool,
    pub dex2oat_wrapper_enabled: bool,
    pub socket_path: String,
    pub db_path: String,
    pub android_version: String,
    pub android_sdk: String,
    pub abi: String,
    pub kernel: String,
    pub memfd_cached_assets: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LogEntry {
    pub timestamp_ms: u64,
    pub level: u8,
    pub pid: u32,
    pub uid: u32,
    pub tag: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HookDebugEntry {
    pub pid: u32,
    pub process_name: String,
    pub module_pkg: String,
    pub target_method: String,
    pub hook_id: String,
    pub priority: i32,
    pub api_version: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CtlResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub data: Option<serde_json::Value>,
}

impl CtlResponse {
    pub fn ok<T: Serialize>(data: T) -> Self {
        Self {
            ok: true,
            error: None,
            data: Some(serde_json::to_value(data).unwrap_or(serde_json::Value::Null)),
        }
    }

    pub fn ok_empty() -> Self {
        Self {
            ok: true,
            error: None,
            data: None,
        }
    }

    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            error: Some(msg.into()),
            data: None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_frame_header() {
        let h = FrameHeader::new(OpCode::ZygiskCheckApp, 128, 3);
        let bytes = h.to_bytes();
        let parsed = FrameHeader::from_bytes(&bytes).unwrap();
        assert_eq!(h, parsed);
    }

    #[test]
    fn roundtrip_zygisk_request_and_reply() {
        let req = ZygiskCheckRequest {
            uid: 10245,
            pid: 9876,
            abi: TargetAbi::Arm64V8a,
            is_system_server: false,
            package_name: "com.example.target".into(),
            process_name: "com.example.target:remote".into(),
        };
        let dec = ZygiskCheckRequest::decode(&req.encode()).unwrap();
        assert_eq!(req, dec);

        let rep = ZygiskCheckReply {
            inject: true,
            api_flags: api_flags::NEED_API_102 | api_flags::HOOK_DEBUG,
            bridge_tx_code: 0x3A17_9C45,
            bridge_token_seed: 0x7E4B_219D,
            core_dex: b"dex\n035\0core".to_vec(),
            api82_dex: Vec::new(),
            api100_dex: Vec::new(),
            api102_dex: b"dex\n035\0api102".to_vec(),
            modules: vec![InjectedModuleDescriptor {
                api_version: 102,
                flags: 0,
                package_name: "io.example.mod".into(),
                apk_path: "/data/app/base.apk".into(),
                init_classes: "io.example.mod.Entry".into(),
                native_libs: "libmod_native.so".into(),
                dex_blobs: vec![b"dex\n035\0mod".to_vec()],
                prefs: vec![PreloadedPrefBlob {
                    group_name: "ModulePrefs".into(),
                    content: "<map><boolean name=\"enabled\" value=\"true\"/></map>".into(),
                }],
            }],
        };
        let rep_dec = ZygiskCheckReply::decode(&rep.encode()).unwrap();
        assert_eq!(rep, rep_dec);
    }
}
