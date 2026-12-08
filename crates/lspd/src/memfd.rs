//! Anonymous sealed `memfd` cache for framework binaries (`liblspd_bridge.so`),
//! decoupled DEX files (`framework-core.dex`, `framework-api82.dex`, `framework-api102.dex`),
//! and active Xposed module APKs.
//!
//! Because FDs are sealed (`F_SEAL_WRITE | F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL`)
//! and transferred via `SCM_RIGHTS`, target apps load everything purely from anonymous
//! memory (`android_dlopen_ext` + `InMemoryDexClassLoader`) without opening files on disk.

use std::collections::HashMap;
use std::path::Path;

#[cfg(unix)]
use std::os::unix::io::{AsRawFd, FromRawFd, OwnedFd, RawFd};

pub struct MemfdAsset {
    pub name: String,
    pub size: usize,
    #[cfg(unix)]
    fd: OwnedFd,
    #[cfg(not(unix))]
    _bytes: Vec<u8>,
}

impl MemfdAsset {
    #[cfg(unix)]
    pub fn raw_fd(&self) -> RawFd {
        self.fd.as_raw_fd()
    }
}

pub struct MemfdCache {
    assets: HashMap<String, MemfdAsset>,
}

impl MemfdCache {
    pub fn new() -> Self {
        Self {
            assets: HashMap::new(),
        }
    }

    pub fn load_file(&mut self, key: &str, path: &Path) -> std::io::Result<()> {
        let bytes = std::fs::read(path)?;
        self.load_bytes(key, &bytes)
    }

    pub fn load_bytes(&mut self, key: &str, data: &[u8]) -> std::io::Result<()> {
        let asset = create_sealed_memfd(key, data)?;
        self.assets.insert(key.to_string(), asset);
        Ok(())
    }

    pub fn get(&self, key: &str) -> Option<&MemfdAsset> {
        self.assets.get(key)
    }

    pub fn keys(&self) -> Vec<String> {
        let mut keys: Vec<String> = self.assets.keys().cloned().collect();
        keys.sort();
        keys
    }
}

#[cfg(unix)]
fn create_sealed_memfd(name: &str, data: &[u8]) -> std::io::Result<MemfdAsset> {
    use std::ffi::CString;

    // Deliberately use an innocuous anonymous name (no "lsposed" / "xposed" string in /proc/self/fd!)
    let anon_name = CString::new("jit-cache").unwrap();
    let flags = libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING;

    // SAFETY: Direct Linux/Android syscall `SYS_memfd_create`.
    let fd = unsafe { libc::syscall(libc::SYS_memfd_create, anon_name.as_ptr(), flags) as i32 };
    if fd < 0 {
        return Err(std::io::Error::last_os_error());
    }
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };

    let mut written = 0usize;
    while written < data.len() {
        let n = unsafe {
            libc::write(
                owned.as_raw_fd(),
                data[written..].as_ptr() as *const libc::c_void,
                data.len() - written,
            )
        };
        if n < 0 {
            let err = std::io::Error::last_os_error();
            if err.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        written += n as usize;
    }

    unsafe {
        libc::lseek(owned.as_raw_fd(), 0, libc::SEEK_SET);
        // Seal against writes and resizing so target processes can safely mmap/read-only share it.
        let seals = libc::F_SEAL_SHRINK | libc::F_SEAL_GROW | libc::F_SEAL_WRITE | libc::F_SEAL_SEAL;
        let _ = libc::fcntl(owned.as_raw_fd(), libc::F_ADD_SEALS, seals);
    }

    Ok(MemfdAsset {
        name: name.to_string(),
        size: data.len(),
        fd: owned,
    })
}

#[cfg(not(unix))]
fn create_sealed_memfd(name: &str, data: &[u8]) -> std::io::Result<MemfdAsset> {
    Ok(MemfdAsset {
        name: name.to_string(),
        size: data.len(),
        _bytes: data.to_vec(),
    })
}
