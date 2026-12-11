//! Raw `epoll`-driven Unix Domain Socket server with `SCM_RIGHTS` FD passing
//! and `SO_PEERCRED` peer authentication. Zero async-runtime overhead!

#[cfg(unix)]
mod unix_impl {
    use crate::state::DaemonState;
    use lspd_protocol::{
        CtlRequest, CtlResponse, FrameHeader, HookDebugEntry, OpCode, ZygiskCheckRequest,
        FRAME_HEADER_LEN,
    };
    use std::ffi::CString;
    use std::fs::File;
    use std::io;
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::io::{AsRawFd, RawFd};
    use std::path::Path;
    use std::sync::atomic::Ordering;
    use std::sync::Arc;

    const MAX_EPOLL_EVENTS: usize = 64;
    const MAX_FDS_PER_MSG: usize = 64;

    #[derive(Debug, Clone, Copy)]
    struct PeerCred {
        pid: u32,
        uid: u32,
        gid: u32,
    }

    pub fn run_epoll_server(state: Arc<DaemonState>) -> io::Result<()> {
        let sock_path = &state.socket_path;
        if let Some(parent) = sock_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let _ = std::fs::remove_file(sock_path);

        let listen_fd = create_uds_listener(sock_path)?;
        // Allow companion/app/ctl connections; peer credentials are enforced per-opcode.
        unsafe {
            let cpath = CString::new(sock_path.as_os_str().as_bytes())
                .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e))?;
            libc::chmod(cpath.as_ptr(), 0o660);
        }

        let epfd = unsafe { libc::epoll_create1(libc::EPOLL_CLOEXEC) };
        if epfd < 0 {
            unsafe { libc::close(listen_fd) };
            return Err(io::Error::last_os_error());
        }

        let mut ev = libc::epoll_event {
            events: libc::EPOLLIN as u32,
            u64: listen_fd as u64,
        };
        if unsafe { libc::epoll_ctl(epfd, libc::EPOLL_CTL_ADD, listen_fd, &mut ev) } < 0 {
            let err = io::Error::last_os_error();
            unsafe {
                libc::close(epfd);
                libc::close(listen_fd);
            }
            return Err(err);
        }

        let mut events = [libc::epoll_event { events: 0, u64: 0 }; MAX_EPOLL_EVENTS];
        while !state.shutdown.load(Ordering::Relaxed) {
            let n = unsafe {
                libc::epoll_wait(epfd, events.as_mut_ptr(), MAX_EPOLL_EVENTS as i32, 500)
            };
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                break;
            }
            for ev in &events[..n as usize] {
                if ev.u64 as RawFd == listen_fd {
                    loop {
                        let client_fd = unsafe {
                            libc::accept4(
                                listen_fd,
                                std::ptr::null_mut(),
                                std::ptr::null_mut(),
                                libc::SOCK_CLOEXEC,
                            )
                        };
                        if client_fd < 0 {
                            let err = io::Error::last_os_error();
                            if err.kind() == io::ErrorKind::WouldBlock
                                || err.kind() == io::ErrorKind::Interrupted
                            {
                                break;
                            }
                            break;
                        }
                        let st = Arc::clone(&state);
                        std::thread::spawn(move || {
                            handle_client(client_fd, &st);
                            unsafe { libc::close(client_fd) };
                        });
                    }
                }
            }
        }

        unsafe {
            libc::close(epfd);
            libc::close(listen_fd);
        }
        let _ = std::fs::remove_file(sock_path);
        Ok(())
    }

    fn create_uds_listener(path: &Path) -> io::Result<RawFd> {
        let fd = unsafe {
            libc::socket(
                libc::AF_UNIX,
                libc::SOCK_STREAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC,
                0,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }

        let mut addr: libc::sockaddr_un = unsafe { std::mem::zeroed() };
        addr.sun_family = libc::AF_UNIX as libc::sa_family_t;
        let bytes = path.as_os_str().as_bytes();
        if bytes.len() >= addr.sun_path.len() {
            unsafe { libc::close(fd) };
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "socket path too long",
            ));
        }
        for (i, &b) in bytes.iter().enumerate() {
            addr.sun_path[i] = b as libc::c_char;
        }

        let len = std::mem::size_of::<libc::sockaddr_un>() as libc::socklen_t;
        if unsafe { libc::bind(fd, &addr as *const _ as *const libc::sockaddr, len) } < 0 {
            let err = io::Error::last_os_error();
            unsafe { libc::close(fd) };
            return Err(err);
        }
        if unsafe { libc::listen(fd, 128) } < 0 {
            let err = io::Error::last_os_error();
            unsafe { libc::close(fd) };
            return Err(err);
        }
        Ok(fd)
    }

    fn get_peer_cred(fd: RawFd) -> PeerCred {
        let mut cred: libc::ucred = unsafe { std::mem::zeroed() };
        let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
        let rc = unsafe {
            libc::getsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_PEERCRED,
                &mut cred as *mut _ as *mut libc::c_void,
                &mut len,
            )
        };
        if rc == 0 {
            PeerCred {
                pid: cred.pid as u32,
                uid: cred.uid,
                gid: cred.gid,
            }
        } else {
            PeerCred {
                pid: 0,
                uid: u32::MAX,
                gid: u32::MAX,
            }
        }
    }

    fn handle_client(fd: RawFd, state: &DaemonState) {
        let cred = get_peer_cred(fd);
        loop {
            let Ok((hdr, payload)) = recv_frame(fd) else {
                break;
            };
            let Some(op) = OpCode::from_u16(hdr.opcode) else {
                let _ = send_frame(fd, OpCode::Error, b"unknown opcode", &[]);
                break;
            };

            match op {
                OpCode::ZygiskCheckApp => {
                    // Only root (zygote / Zygisk companion) may query injection payloads.
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    match ZygiskCheckRequest::decode(&payload) {
                        Ok(req) => {
                            let (reply, fds) = state.handle_zygisk_check(&req);
                            if let Err(e) = send_frame(
                                fd,
                                OpCode::ZygiskCheckAppReply,
                                &reply.encode(),
                                &fds,
                            ) {
                                state.push_log(
                                    6,
                                    cred.pid,
                                    cred.uid,
                                    "lspd-ipc",
                                    format!(
                                        "send_frame failed for {} (fds={}): {e}",
                                        req.package_name,
                                        fds.len()
                                    ),
                                );
                            } else if reply.inject {
                                state.push_log(
                                    4,
                                    req.pid,
                                    req.uid,
                                    "lspd-ipc",
                                    format!(
                                        "inject {} ({} mods, {} fds, flags=0x{:02x})",
                                        req.package_name,
                                        reply.modules.len(),
                                        fds.len(),
                                        reply.api_flags
                                    ),
                                );
                            }
                        }
                        Err(e) => {
                            let _ = send_frame(fd, OpCode::Error, e.to_string().as_bytes(), &[]);
                        }
                    }
                }
                OpCode::Dex2OatQuery => {
                    let enabled = u8::from(state.is_dex2oat_wrapper_enabled());
                    let _ = send_frame(fd, OpCode::Dex2OatReply, &[enabled], &[]);
                }
                OpCode::ModuleLog => {
                    // payload: [level: u8][tag_len: u16][tag][msg]
                    if payload.len() >= 3 {
                        let level = payload[0];
                        let tag_len = u16::from_le_bytes([payload[1], payload[2]]) as usize;
                        if payload.len() >= 3 + tag_len {
                            let tag = String::from_utf8_lossy(&payload[3..3 + tag_len]).into_owned();
                            let msg = String::from_utf8_lossy(&payload[3 + tag_len..]).into_owned();
                            state.push_log(level, cred.pid, cred.uid, tag, msg);
                        }
                    }
                }
                OpCode::HookDebugRecord => {
                    if let Ok(entry) = serde_json::from_slice::<HookDebugEntry>(&payload) {
                        state.record_hook_debug(entry);
                    }
                }
                OpCode::RemotePrefsGet => {
                    // JSON: {"module_pkg":"...","group":"...","user_id":0}
                    if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&payload) {
                        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
                        let group = v["group"].as_str().unwrap_or("default");
                        let user_id = v["user_id"]
                            .as_i64()
                            .map(|u| u as i32)
                            .unwrap_or_else(|| (cred.uid / 100_000) as i32);
                        let body = state.handle_remote_prefs(module_pkg, user_id, group);
                        let _ = send_frame(fd, OpCode::CtlResponse, &body, &[]);
                    }
                }
                OpCode::RemotePrefsSet => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    let body = state.handle_remote_prefs_set(&payload);
                    let _ = send_frame(fd, OpCode::CtlResponse, &body, &[]);
                }
                OpCode::RemotePrefsDelete => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    let body = state.handle_remote_prefs_delete(&payload);
                    let _ = send_frame(fd, OpCode::CtlResponse, &body, &[]);
                }
                OpCode::RemoteFileList => {
                    let module_pkg = String::from_utf8_lossy(&payload);
                    let files = state.list_remote_files(module_pkg.trim());
                    let body = serde_json::to_vec(&files).unwrap_or_else(|_| b"[]".to_vec());
                    let _ = send_frame(fd, OpCode::CtlResponse, &body, &[]);
                }
                OpCode::RemoteFileOpen => {
                    if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&payload) {
                        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
                        let name = v["name"].as_str().unwrap_or("");
                        if name.contains('/') || name.contains("..") || name.is_empty() {
                            let _ = send_frame(fd, OpCode::Error, b"invalid file name", &[]);
                        } else {
                            let path = state.remote_files_dir(module_pkg).join(name);
                            match File::open(&path) {
                                Ok(file) => {
                                    crate::state::label_lsposed_file_fd(file.as_raw_fd());
                                    let _ = send_frame(
                                        fd,
                                        OpCode::CtlResponse,
                                        b"ok",
                                        &[file.as_raw_fd()],
                                    );
                                }
                                Err(e) => {
                                    let _ = send_frame(
                                        fd,
                                        OpCode::Error,
                                        e.to_string().as_bytes(),
                                        &[],
                                    );
                                }
                            }
                        }
                    }
                }
                OpCode::RemoteFileOpenRw => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&payload) {
                        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
                        let name = v["name"].as_str().unwrap_or("");
                        if name.contains('/') || name.contains("..") || name.is_empty() {
                            let _ = send_frame(fd, OpCode::Error, b"invalid file name", &[]);
                        } else {
                            let path = state.remote_files_dir(module_pkg).join(name);
                            match std::fs::OpenOptions::new()
                                .read(true)
                                .write(true)
                                .create(true)
                                .open(&path)
                            {
                                Ok(file) => {
                                    crate::state::label_lsposed_file_fd(file.as_raw_fd());
                                    let _ = send_frame(
                                        fd,
                                        OpCode::CtlResponse,
                                        b"ok",
                                        &[file.as_raw_fd()],
                                    );
                                }
                                Err(e) => {
                                    let _ = send_frame(
                                        fd,
                                        OpCode::Error,
                                        e.to_string().as_bytes(),
                                        &[],
                                    );
                                }
                            }
                        }
                    }
                }
                OpCode::RemoteFileDelete => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&payload) {
                        let module_pkg = v["module_pkg"].as_str().unwrap_or("");
                        let name = v["name"].as_str().unwrap_or("");
                        let ok = state.delete_remote_file(module_pkg, name);
                        let body: &[u8] = if ok { b"{\"ok\":true}" } else { b"{\"ok\":false}" };
                        let _ = send_frame(fd, OpCode::CtlResponse, body, &[]);
                    }
                }
                OpCode::LogsOpenFd => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    let verbose = serde_json::from_slice::<serde_json::Value>(&payload)
                        .ok()
                        .and_then(|v| v["verbose"].as_bool())
                        .unwrap_or(false);
                    let path = state.log_file_path(verbose);
                    match std::fs::OpenOptions::new()
                        .read(true)
                        .write(true)
                        .create(true)
                        .open(&path)
                    {
                        Ok(file) => {
                            crate::state::label_lsposed_file_fd(file.as_raw_fd());
                            let _ = send_frame(
                                fd,
                                OpCode::CtlResponse,
                                b"ok",
                                &[file.as_raw_fd()],
                            );
                        }
                        Err(e) => {
                            let _ = send_frame(fd, OpCode::Error, e.to_string().as_bytes(), &[]);
                        }
                    }
                }
                OpCode::ManagerOp => {
                    if cred.uid != 0 {
                        let _ = send_frame(fd, OpCode::Error, b"permission denied", &[]);
                        break;
                    }
                    let body = state.handle_manager_op(&payload);
                    let _ = send_frame(fd, OpCode::CtlResponse, &body, &[]);
                }
                OpCode::CtlRequest => {
                    if cred.uid != 0 {
                        let resp = CtlResponse::err("lspctl requires UID 0 (root)");
                        let bytes = serde_json::to_vec(&resp).unwrap_or_default();
                        let _ = send_frame(fd, OpCode::CtlResponse, &bytes, &[]);
                        break;
                    }
                    let resp = match serde_json::from_slice::<CtlRequest>(&payload) {
                        Ok(req) => state.handle_ctl(req),
                        Err(e) => CtlResponse::err(format!("invalid ctl json: {e}")),
                    };
                    let bytes = serde_json::to_vec(&resp).unwrap_or_default();
                    let _ = send_frame(fd, OpCode::CtlResponse, &bytes, &[]);
                }
                _ => {
                    let _ = send_frame(fd, OpCode::Error, b"unexpected opcode", &[]);
                    break;
                }
            }
        }
    }

    fn read_exact_fd(fd: RawFd, buf: &mut [u8]) -> io::Result<()> {
        let mut off = 0;
        while off < buf.len() {
            let n = unsafe {
                libc::read(
                    fd,
                    buf[off..].as_mut_ptr() as *mut libc::c_void,
                    buf.len() - off,
                )
            };
            if n == 0 {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "eof"));
            }
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            off += n as usize;
        }
        Ok(())
    }

    fn recv_frame(fd: RawFd) -> io::Result<(FrameHeader, Vec<u8>)> {
        let mut hdr_buf = [0u8; FRAME_HEADER_LEN];
        read_exact_fd(fd, &mut hdr_buf)?;
        let hdr = FrameHeader::from_bytes(&hdr_buf)?;
        let mut payload = vec![0u8; hdr.payload_len as usize];
        if !payload.is_empty() {
            read_exact_fd(fd, &mut payload)?;
        }
        Ok((hdr, payload))
    }

    /// Sends frame header + payload, attaching `fds` via `SCM_RIGHTS` on the header message.
    pub fn send_frame(fd: RawFd, opcode: OpCode, payload: &[u8], fds: &[RawFd]) -> io::Result<()> {
        if fds.len() > MAX_FDS_PER_MSG {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "too many fds in single frame",
            ));
        }
        let hdr = FrameHeader::new(opcode, payload.len(), fds.len());
        let hdr_bytes = hdr.to_bytes();

        // Send header + SCM_RIGHTS ancillary data atomically via sendmsg
        let mut iov = libc::iovec {
            iov_base: hdr_bytes.as_ptr() as *mut libc::c_void,
            iov_len: hdr_bytes.len(),
        };

        let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
        msg.msg_iov = &mut iov;
        msg.msg_iovlen = 1;

        let fds_bytes_len = std::mem::size_of_val(fds);
        let cmsg_space = if fds.is_empty() {
            0
        } else {
            unsafe { libc::CMSG_SPACE(fds_bytes_len as u32) as usize }
        };
        // Guarantee 8-byte alignment for struct cmsghdr on aarch64
        let mut cmsg_buf = vec![0u64; (cmsg_space + 7) / 8];

        if !fds.is_empty() {
            msg.msg_control = cmsg_buf.as_mut_ptr() as *mut libc::c_void;
            msg.msg_controllen = cmsg_space as _;
            unsafe {
                let cmsg = libc::CMSG_FIRSTHDR(&msg);
                (*cmsg).cmsg_level = libc::SOL_SOCKET;
                (*cmsg).cmsg_type = libc::SCM_RIGHTS;
                (*cmsg).cmsg_len = libc::CMSG_LEN(fds_bytes_len as u32) as _;
                std::ptr::copy_nonoverlapping(
                    fds.as_ptr() as *const u8,
                    libc::CMSG_DATA(cmsg),
                    fds_bytes_len,
                );
            }
        }

        loop {
            let n = unsafe { libc::sendmsg(fd, &msg, libc::MSG_NOSIGNAL) };
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            if (n as usize) != hdr_bytes.len() {
                return Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    "short sendmsg on header",
                ));
            }
            break;
        }

        // Write payload bytes
        let mut off = 0;
        while off < payload.len() {
            let n = unsafe {
                libc::send(
                    fd,
                    payload[off..].as_ptr() as *const libc::c_void,
                    payload.len() - off,
                    libc::MSG_NOSIGNAL,
                )
            };
            if n < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            off += n as usize;
        }
        Ok(())
    }
}

#[cfg(unix)]
pub use unix_impl::run_epoll_server;

#[cfg(not(unix))]
pub fn run_epoll_server(_state: std::sync::Arc<crate::state::DaemonState>) -> std::io::Result<()> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "lspd UDS/epoll server runs on Android/Linux targets",
    ))
}
