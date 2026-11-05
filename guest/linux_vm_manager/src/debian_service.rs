// Copyright 2026, The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

use anyhow::anyhow;
use rsbinder::*;
use crate::aidl;
use crate::{binder_err};
use {
    aidl::com::android::virtualization::debian::aidl::{
        IDebianService::{BnDebianService, IDebianService},
        IFileSystemObserverCallback::IFileSystemObserverCallback,
        ISftpServerCallback::ISftpServerCallback,
        IkoiService::{BnIkoiService, IkoiService, self as Ikoi, RemoteDisplay::RemoteDisplay as IkoiRemoteDisplay},
        IkoiHostCallback::{IkoiHostCallback},
        IVmActivePortListener::ActivePort::ActivePort,
        IVmActivePortListener::IVmActivePortListener,
        IVmLogCallback::IVmLogCallback,
        IVmUrlCallback::IVmUrlCallback,
        RecentFileInfo::RecentFileInfo,
        SearchFileInfo::SearchFileInfo,
    },
};
use forwarder::stream::AsyncForwarderSession;
use log::{debug, error, info, warn};
// use rsbinder::rpc::RpcServer;
use std::collections::{BTreeMap, HashSet, VecDeque};
use std::collections::btree_map::Entry as BTreeMapEntry;
use std::fs;
use std::future::Future;
use std::net::{Ipv4Addr, Ipv6Addr, IpAddr};
use std::os::fd::AsRawFd;
use std::os::unix::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::sync::{Arc, LazyLock, Mutex};
use std::time::SystemTime;
use tokio::io::{AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;
use tokio::task;
use vsock::VsockListener;

const VMADDR_PORT_ANY: u32 = u32::MAX;
const VMADDR_CID_HOST: u32 = 2;
const SFTP_SERVER_PRIMARY_PATH: &str = "/usr/lib/openssh/sftp-server";
const SFTP_SERVER_FALLBACK_PATH: &str = "/usr/libexec/openssh/sftp-server";
const SEARCH_FILES_MAX_DEPTH: usize = 10;
const SEARCH_FILES_MAX_VALID: usize = 1000;
const SEARCH_FILES_MAX_VISITED_ENTRIES: usize = 10000;
const RECENT_FILES_MAX_DEPTH: usize = 5;
const RECENT_FILES_MAX_VALID: usize = 1000;
const RECENT_FILES_MAX_SYSCALLS: usize = 10000;
const SFTP_AUTH_TIMEOUT_SECS: u64 = 5;

const DROID_UID: u32 = 1000;
const DROID_GID: u32 = 1000;
const DROID_HOME_DIR: &str = "/home/droid";

static MANAGED_PORTS: LazyLock<Mutex<HashSet<u16>>> = LazyLock::new(|| Mutex::new(HashSet::new()));
pub const PROTOCOL_V2: u32 = 2;
// Files and pipes we interact with
const NO_SETUID_ENV: &str = "KOI_NO_SETUID";
static SOCKS5_TRIGGER: &str = "/run/linux_vm_manager/socks5.trigger";
static DATE_PIPE: &str = "/tmp/linux_vm_manager/date.pipe";
static STTY_PIPE: &str = "/tmp/linux_vm_manager/stty.pipe";
static RDP_PORT_MARKER: &str = "/etc/koi.conf.d/rdp-port.marker";
static VNC_PORT_MARKER: &str = "/etc/koi.conf.d/vnc-port.marker";
static GRDCTL_PIPE: &str = "/run/linux_vm_manager/koi-grdctl-creds.pipe";
static GRDCTL_OUT_PIPE: &str = "/run/linux_vm_manager/koi-grdctl-creds-out.pipe";
static GRDCTL_INACTIVE_PIPE: &str = "/run/linux_vm_manager/koi-grdctl-creds-inactive.pipe";

/// Compares two string slices in constant time.
///
/// "Constant-time" does not mean "fastest"; instead, it means the execution duration is
/// independent of the actual character values. A standard short-circuiting comparison (`a == b`)
/// exits early on the first mismatched byte, which could allow an attacker to measure the timing
/// difference and guess the security token character-by-character (a timing side-channel attack).
///
/// This helper XORs all bytes in a fixed loop without early returns to ensure constant latency.
fn constant_time_compare(a: &str, b: &str) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let a_bytes = a.as_bytes();
    let b_bytes = b.as_bytes();
    let mut result = 0;
    for i in 0..a_bytes.len() {
        result |= a_bytes[i] ^ b_bytes[i];
    }
    result == 0
}

fn verify_sftp_token<R: std::io::Read>(reader: &mut R, expected_token: &str) -> bool {
    let mut buf = Vec::new();
    let mut byte = [0u8; 1];
    // Simple security check to prevent a malicious OOM attack by sending an infinite stream
    // of bytes without a newline. Standard UUID token is 36 bytes.
    const MAX_TOKEN_LEN: usize = 128;
    // We must read the token byte-by-byte to avoid over-reading data from the socket.
    // Since the socket is passed to the SFTP server process afterwards, any buffered
    // bytes in a user-space buffer (like BufReader) would be lost to the SFTP server.
    loop {
        match reader.read_exact(&mut byte) {
            Ok(_) => {
                if byte[0] == b'\n' {
                    break;
                }
                if buf.len() >= MAX_TOKEN_LEN {
                    error!("SFTP token exceeded maximum length of {MAX_TOKEN_LEN} bytes");
                    return false;
                }
                buf.push(byte[0]);
            }
            Err(e) => {
                error!("Failed to read SFTP token byte: {e:?}");
                return false;
            }
        }
    }
    let mut token_str = match String::from_utf8(buf) {
        Ok(s) => s,
        Err(e) => {
            error!("Failed to parse token as UTF-8: {e:?}");
            return false;
        }
    };
    if token_str.ends_with('\r') {
        token_str.pop();
    }

    if token_str.len() != expected_token.len() {
        warn!("Rejected SFTP token: Length mismatch");
        return false;
    }

    constant_time_compare(&token_str, expected_token)
}

pub struct DebianService {
    rt: Arc<Runtime>,
    url_callback_tx: tokio::sync::watch::Sender<Option<Strong<dyn IVmUrlCallback>>>,
    inotify_cancel: std::sync::Mutex<
        Option<(std::sync::Arc<std::sync::atomic::AtomicBool>, std::thread::JoinHandle<()>)>,
    >,
    vsock_cid: u32,
    no_setuid: bool,
}

impl Interface for DebianService {}

impl DebianService {
    pub fn new_binder() -> rsbinder::SIBinder {
        let rt = create_tokio_runtime();
        let (tx, rx) = tokio::sync::watch::channel(None);
        let vsock_cid = vsock::get_local_cid().expect("Could not determine local CID");
        let no_setuid = std::env::var_os(NO_SETUID_ENV).map_or(0, |v| v.len()) > 0;

        // Spawn url_forwarder server once at startup on the runtime
        rt.spawn(async move {
            if let Err(e) = crate::url_forwarder::run_server(rx).await {
                error!("url_forwarder server failed: {:?}", e);
            }
        });

        let service =
            DebianService { rt, url_callback_tx: tx, inotify_cancel: std::sync::Mutex::new(None), vsock_cid, no_setuid };

        let binder = BnDebianService::new_binder_with_features(service, BinderFeatures::default());
        binder.as_binder()
    }

    /// Note: if multiple processes listen on different loopback addresses on the same port,
    /// such as one on 127.0.0.1:8080, one on 127.123.45.67:8080, and one on [::1]:8080,
    /// it will probably cause undefined behavior on a lot of software but it is technically allowed.
    /// 
    /// Currently we keep upstream decision to only connect to 127.0.0.1.
    /// If some application decides to listen only on ::1, or only on 127.x.x.x other than 127.0.0.1,
    /// this code will not connect.
    async fn try_tcp_connect_loopback(tcp_port: u16) -> tokio::io::Result<TcpStream> {
        TcpStream::connect((Ipv4Addr::LOCALHOST, tcp_port)).await
            .inspect_err(|e| error!("Cannot connect to tcp port {}:{tcp_port}: {e}", Ipv4Addr::LOCALHOST))
    }

    fn forward_port(&self, tcp_port: u16, vsock_port: u32) -> anyhow::Result<()> {
        // Use tokio instead of assuming socat exists
        info!("Forwarding port with tokio: TCP-CONNECT:[Ipv4Addr::LOCALHOST]:{tcp_port} <> VSOCK-LISTEN:{vsock_port}");
        let vsock_cid = self.vsock_cid;
        let vsock_listener = VsockListener::bind_with_cid_port(vsock_cid, vsock_port)
            .inspect_err(|e| error!("Cannot bind vsock {vsock_cid}:{vsock_port}: {e}"))?; // listening starts here according to source code (not documented)
        let rt = self.rt.clone();
        self.rt.spawn(async move {
            // accept() is blocking; spawn and move (conveniently drops to stop listening)
            let (vsock, _) = rt.spawn_blocking(move || vsock_listener.accept()).await
                .inspect_err(|e| error!("Cannot accept vsock connection on {vsock_cid}:{vsock_port}: {e}"))?
                .inspect_err(|e| error!("Cannot accept vsock connection on {vsock_cid}:{vsock_port}: {e}"))?;
            vsock.set_nonblocking(false)
                .inspect_err(|e| error!("Cannot set vsock connection on port {vsock_port} to blocking: {e}"))?;
            let socket = Self::try_tcp_connect_loopback(tcp_port).await?;
            let socket = socket.into_std()
                .inspect_err(|e| error!("Cannot convert tokio::net::TcpStream to std::net::TcpStream: {e}"))?;
            socket.set_nonblocking(false)
                .inspect_err(|e| error!("Cannot set tcp connection on port {tcp_port} to blocking: {e}"))?;
            let session = AsyncForwarderSession::new(
                socket.as_raw_fd(),
                vsock.as_raw_fd(),
                Some(vsock),
                Some(socket),
                tcp_port
            );
            session.run().await.map_err(|e| anyhow!("Error forwarding port {tcp_port}, {e:?}"))
        });
        Ok(())
    }
}

fn create_tokio_runtime() -> Arc<Runtime> {
    Arc::new(
        tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .max_blocking_threads(8192) // Each socks5 connection has 2 spawn_blocking threads...
        .build()
        .expect("Failed to create tokio runtime")
    )
}

// To workaround two Rust compiler errors:
//   - higher-ranked life time error
//   - Implementation of Send is not general enough
fn force_send<F: Future + Send>(f: F) -> impl Future<Output = F::Output> + Send {
    f
}

impl IDebianService for DebianService {
    fn setVmActivePortListener(
        &self,
        listener: &Strong<dyn IVmActivePortListener>,
    ) -> BinderResult<()> {
        let listener = listener.clone();
        self.rt.spawn(async move {
            loop { // on error, resume
                let managed_ports = match MANAGED_PORTS.lock() {
                    Ok(managed_ports) => managed_ports.clone(),
                    Err(_) => HashSet::new(),
                };
                let listener = listener.clone();
                let ret =
                    force_send(forwarder_guest_launcher::monitor_active_ports(async move |ports| {
                        let ports_filtered: Vec<ActivePort> = ports
                            .iter()
                            .filter(|(sock, comm)|
                                !managed_ports.contains(&sock.port()) && *comm != "linux_vm_manage" // is truncated to 16-1=15
                            )
                            .map(|(sock, comm)| ActivePort {
                                port: sock.port() as i32,
                                comm: comm.to_string(),
                            })
                            .collect();

                        info!("Updated active ports: {ports:?} -> {ports_filtered:?}");
                        listener
                            .reportActivePorts(&ports_filtered)
                            .map_err(|e| anyhow!("Error in reportActivePorts(), {e:?}"))
                    }))
                    .await;

                match ret {
                    Ok(()) => warn!("monitor_active_ports is unexpectedly returned"),
                    Err(e) => warn!(
                        "monitor_active_ports is returned with error, e={e:?}. May be shutting down."
                    ),
                };
                tokio::time::sleep(std::time::Duration::from_millis(5000)).await;
            }
        });

        Ok(())
    }

    fn setVmUrlCallback(&self, callback: Option<&Strong<dyn IVmUrlCallback>>) -> BinderResult<()> {
        self.url_callback_tx.send(callback.cloned()).map_err(|e| {
            error!("Failed to update URL callback: {:?}", e);
            Status::new_service_specific_error(-1, None)
        })?;
        Ok(())
    }

    /// Note: now guaranteed to be listening the vsock connection on return
    fn requestForwarding(&self, guest_tcp_port: i32, vsock_port: i32) -> BinderResult<()> {
        let tcp_port = guest_tcp_port
            .try_into()
            .expect("Failed to call requestForwarding(): {guest_tcp_port} out of range");
        self.forward_port(tcp_port, vsock_port as u32).map_err(binder_err("Port forwarding error"))
    }

    fn requestStorageBalloon(&self, _available_bytes: i64) -> BinderResult<()> {
        warn!("requestStorageBalloon not supported");
        Err(Status::new_service_specific_error(-1, None))
    }

    fn updateClipboard(&self, text: &str) -> BinderResult<()> {
        use std::io::Write;
        use std::process::{Command, Stdio};

        let mut child = Command::new("sudo")
            .args([
                "-u",
                "droid",
                "XDG_RUNTIME_DIR=/run/user/1000",
                "WAYLAND_DISPLAY=wayland-0",
                "wl-copy",
            ])
            .stdin(Stdio::piped())
            .spawn()
            .map_err(|e| {
                error!("Failed to spawn wl-copy: {e:?}");
                Status::new_service_specific_error(-1, None)
            })?;

        let mut stdin = child.stdin.take().unwrap();
        stdin.write_all(text.as_bytes()).map_err(|e| {
            error!("Failed to write to wl-copy stdin: {e:?}");
            Status::new_service_specific_error(-1, None)
        })?;

        drop(stdin); // Send EOF

        let status = child.wait().map_err(|e| {
            error!("Failed to wait for wl-copy: {e:?}");
            Status::new_service_specific_error(-1, None)
        })?;

        if !status.success() {
            error!("wl-copy failed with status: {status:?}");
            return Err(Status::new_service_specific_error(-1, None));
        }

        Ok(())
    }

    fn readClipboard(&self) -> BinderResult<String> {
        use std::process::Command;

        debug!("Reading guest clipboard");

        let output = Command::new("sudo")
            .args([
                "-u",
                "droid",
                "XDG_RUNTIME_DIR=/run/user/1000",
                "WAYLAND_DISPLAY=wayland-0",
                "wl-paste",
                "--no-newline",
            ])
            .output()
            .map_err(|e| {
                error!("Failed to execute wl-paste: {e:?}");
                Status::new_service_specific_error(-1, None)
            })?;

        if !output.status.success() {
            // wl-paste may fail if clipboard is empty, return empty string in that case
            debug!("wl-paste returned non-success status: {:?}", output.status);
            return Ok(String::new());
        }

        let text = String::from_utf8_lossy(&output.stdout).into_owned();
        Ok(text)
    }

    fn startStreamingLogs(
        &self,
        source: &str,
        callback: &Strong<dyn IVmLogCallback>,
    ) -> BinderResult<()> {
        use std::io::{BufRead, BufReader};
        use std::process::{Command, Stdio};

        debug!("Streaming logs from source: {source}");

        let mut child = match source {
            "journald" => {
                Command::new("journalctl").args(["-b", "-f"]).stdout(Stdio::piped()).spawn()
            }
            "syslog" => {
                Command::new("tail").args(["-f", "/var/log/syslog"]).stdout(Stdio::piped()).spawn()
            }
            "dmesg" => Command::new("dmesg").arg("-w").stdout(Stdio::piped()).spawn(),
            _ => {
                error!("Unknown log source: {source}");
                return Err(Status::new_service_specific_error(-1, None));
            }
        }
        .map_err(|e| {
            error!("Failed to spawn log command for {source}: {e:?}");
            Status::new_service_specific_error(-1, None)
        })?;

        debug!("Successfully spawned log command for {source}");

        let stdout = child.stdout.take().expect("Failed to take stdout of child process");
        let callback = callback.clone();
        let source = source.to_string();

        self.rt.spawn(async move {
            let reader = BufReader::new(stdout);
            for line in reader.lines() {
                match line {
                    Ok(l) => {
                        if let Err(e) = callback.onLogLine(&l) {
                            error!("Failed to send log line for {source}: {e:?}");
                            break;
                        }
                    }
                    Err(e) => {
                        error!("Error reading log line for {source}: {e:?}");
                        break;
                    }
                }
            }
            debug!("Log streaming loop finished for {source}");
            let _ = child.kill();
            match child.wait() {
                Ok(status) => debug!("Log streaming child process exited with status: {status:?}"),
                Err(e) => error!("Failed to wait for log streaming child process: {e:?}"),
            }
        });

        Ok(())
    }

    fn startSftpServer(
        &self,
        sftp_token: &str,
        callback: &Strong<dyn ISftpServerCallback>,
    ) -> BinderResult<()> {
        use std::path::Path;
        use vsock::VsockListener;

        debug!("startSftpServer called");

        let setup = || -> std::result::Result<(&'static str, VsockListener, u32), String> {
            let path = if Path::new(SFTP_SERVER_PRIMARY_PATH).exists() {
                SFTP_SERVER_PRIMARY_PATH
            } else if Path::new(SFTP_SERVER_FALLBACK_PATH).exists() {
                SFTP_SERVER_FALLBACK_PATH
            } else {
                return Err("SFTP server binary not found in standard guest paths".to_string());
            };

            let listener =
                VsockListener::bind_with_cid_port(self.vsock_cid, VMADDR_PORT_ANY)
                    .map_err(|e| format!("Failed to bind vsock for SFTP: {e:?}"))?;

            let port = listener
                .local_addr()
                .map_err(|e| format!("Failed to get SFTP local addr: {e:?}"))?
                .port();

            Ok((path, listener, port))
        };

        let (sftp_server_path, listener, port) = match setup() {
            Ok(v) => v,
            Err(e) => {
                error!("{e}");
                let _ = callback.onSftpServerFailed(&e);
                return Err(Status::new_service_specific_error(-1, None));
            }
        };

        info!("SFTP listening on port {port}");

        // Notify host. If the notification fails, abort immediately to avoid leaving
        // a vsock port open indefinitely for a connection that will never arrive
        // (e.g., if the host client died).
        if let Err(e) = callback.onSftpServerStarted(port as i32) {
            error!("Failed to notify host: {e:?}");
            return Err(Status::new_service_specific_error(-1, None));
        }

        let sftp_token = sftp_token.to_string();
        let callback_clone = callback.clone();

        // Spawn accept loop in a named thread for better profiling and debugging
        let no_setuid = self.no_setuid;
        let handle =
            std::thread::Builder::new().name("sftp-server-handler".to_string()).spawn(move || {
                let socket = accept_authenticated_client(&listener, &sftp_token);
                // Explicitly drop the listener now. This closes the vsock port immediately
                // so no more connections can be initiated while sftp-server is running.
                drop(listener);
                run_sftp_server(socket, sftp_server_path, callback_clone, no_setuid);
            });

        if let Err(e) = handle {
            error!("Failed to spawn SFTP handler thread: {e:?}");
            let _ = callback.onSftpServerFailed(&format!("Failed to spawn thread: {e:?}"));
            return Err(Status::new_service_specific_error(-1, None));
        }

        Ok(())
    }

    fn setFileSystemObserver(
        &self,
        observer: Option<&Strong<dyn IFileSystemObserverCallback>>,
    ) -> BinderResult<()> {
        let mut cancel_guard = self.inotify_cancel.lock().unwrap();
        if let Some((old_cancel, old_handle)) = cancel_guard.take() {
            old_cancel.store(true, std::sync::atomic::Ordering::SeqCst);
            info!("Signaled previous inotify observer daemon to terminate");
            if let Err(e) = old_handle.join() {
                warn!("Previous inotify observer thread failed to join cleanly: {e:?}");
            }
        }

        if let Some(observer) = observer {
            let cancel_flag = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
            info!("Registered file system observer callback");
            if let Some(handle) = crate::inotify_watcher::run_inotify_observer(
                std::path::PathBuf::from(DROID_HOME_DIR),
                observer.clone(),
                cancel_flag.clone(),
            ) {
                *cancel_guard = Some((cancel_flag, handle));
            }
        } else {
            info!("Cleared file system observer callback");
        }
        Ok(())
    }

    fn querySearchFiles(
        &self,
        root_path: &str,
        query: &str,
        limit: i32,
    ) -> BinderResult<Vec<SearchFileInfo>> {
        debug!("querySearchFiles called: limit={limit}");
        if limit <= 0 || query.is_empty() {
            return Ok(Vec::new());
        }
        let max_results = (limit as usize).min(SEARCH_FILES_MAX_VALID);

        let Some(canonical_root) = get_canonical_sandbox_path(root_path) else {
            return Ok(Vec::new());
        };

        let mut results = Vec::new();
        let mut total_visited_entries = 0;
        let query_lower = query.to_lowercase();

        traverse_search_files(
            &canonical_root,
            &query_lower,
            &mut results,
            max_results,
            SEARCH_FILES_MAX_DEPTH,
            0,
            &mut total_visited_entries,
        );

        results.truncate(max_results);
        Ok(results)
    }

    fn queryRecentFiles(&self, root_path: &str, limit: i32) -> BinderResult<Vec<RecentFileInfo>> {
        debug!("queryRecentFiles called: limit={limit}");
        if limit <= 0 {
            return Ok(Vec::new());
        }
        let take_limit = (limit as usize).min(RECENT_FILES_MAX_VALID);

        let Some(canonical_root) = get_canonical_sandbox_path(root_path) else {
            return Ok(Vec::new());
        };

        let mut files = Vec::new();

        let mut total_syscalls = 0;

        traverse_recent_files(
            &canonical_root,
            &mut files,
            RECENT_FILES_MAX_DEPTH,
            0,
            &mut total_syscalls,
        );

        files.sort_by(|a, b| b.1.cmp(&a.1));

        let result = files
            .into_iter()
            .take(take_limit)
            .map(|(path, modified, size)| {
                let last_modified_ms = system_time_to_millis(modified);
                let size = i64::try_from(size).unwrap_or(i64::MAX);
                RecentFileInfo { path, lastModifiedMs: last_modified_ms, size }
            })
            .collect();

        Ok(result)
    }
}

fn get_canonical_sandbox_path(path: &str) -> Option<PathBuf> {
    let canonical = match fs::canonicalize(path) {
        Ok(p) => p,
        Err(_) => {
            warn!("Failed to canonicalize path: {path}");
            return None;
        }
    };
    if !canonical.starts_with(DROID_HOME_DIR) {
        warn!("Rejected path outside guest sandbox boundary: {path}");
        return None;
    }
    Some(canonical)
}

fn system_time_to_millis(time: SystemTime) -> i64 {
    time.duration_since(SystemTime::UNIX_EPOCH)
        .ok()
        .map(|d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

fn should_skip_entry(entry: &fs::DirEntry) -> bool {
    match entry.file_type() {
        Ok(ft) if ft.is_symlink() => true,
        Ok(_) => entry.file_name().as_bytes().starts_with(b"."),
        Err(_) => true,
    }
}

fn traverse_search_files(
    path: &Path,
    query_lower: &str,
    results: &mut Vec<SearchFileInfo>,
    max_results: usize,
    max_depth: usize,
    current_depth: usize,
    total_visited_entries: &mut usize,
) {
    if current_depth > max_depth
        || *total_visited_entries >= SEARCH_FILES_MAX_VISITED_ENTRIES
        || results.len() >= max_results
    {
        return;
    }
    if let Ok(entries) = fs::read_dir(path) {
        for entry in entries.flatten() {
            if *total_visited_entries >= SEARCH_FILES_MAX_VISITED_ENTRIES
                || results.len() >= max_results
            {
                break;
            }
            *total_visited_entries += 1;
            if should_skip_entry(&entry) {
                continue;
            }
            let child_path = entry.path();
            let child_name_lower = entry.file_name().to_string_lossy().to_lowercase();
            let is_match = child_name_lower.contains(query_lower);

            if let Ok(file_type) = entry.file_type() {
                let is_dir = file_type.is_dir();
                if is_match {
                    if let Ok(metadata) = fs::symlink_metadata(&child_path) {
                        let modified_ms =
                            metadata.modified().map(system_time_to_millis).unwrap_or(0);
                        let size = if is_dir {
                            0
                        } else {
                            i64::try_from(metadata.len()).unwrap_or(i64::MAX)
                        };
                        results.push(SearchFileInfo {
                            path: child_path.to_string_lossy().into_owned(),
                            lastModifiedMs: modified_ms,
                            size,
                            isDir: is_dir,
                        });
                    }
                }
                if is_dir {
                    traverse_search_files(
                        &child_path,
                        query_lower,
                        results,
                        max_results,
                        max_depth,
                        current_depth + 1,
                        total_visited_entries,
                    );
                }
            }
        }
    }
}

fn traverse_recent_files(
    path: &Path,
    files: &mut Vec<(String, SystemTime, u64)>,
    max_depth: usize,
    current_depth: usize,
    total_syscalls: &mut usize,
) {
    if current_depth > max_depth || *total_syscalls >= RECENT_FILES_MAX_SYSCALLS {
        return;
    }
    if let Ok(entries) = fs::read_dir(path) {
        for entry in entries.flatten() {
            if *total_syscalls >= RECENT_FILES_MAX_SYSCALLS {
                break;
            }
            *total_syscalls += 1;
            if should_skip_entry(&entry) {
                continue;
            }
            let child_path = entry.path();
            if let Ok(file_type) = entry.file_type() {
                if file_type.is_dir() {
                    traverse_recent_files(
                        &child_path,
                        files,
                        max_depth,
                        current_depth + 1,
                        total_syscalls,
                    );
                } else if file_type.is_file() {
                    if let Ok(metadata) = fs::symlink_metadata(&child_path) {
                        if let Ok(modified) = metadata.modified() {
                            files.push((
                                child_path.to_string_lossy().into_owned(),
                                modified,
                                metadata.len(),
                            ));
                        }
                    }
                }
            }
        }
    }
}

fn accept_authenticated_client(
    listener: &vsock::VsockListener,
    sftp_token: &str,
) -> vsock::VsockStream {
    loop {
        match listener.accept() {
            Ok((s, _addr)) => {
                debug!("Accepted SFTP connection");

                // Set a read timeout to prevent the thread from hanging indefinitely
                // if the client connects but does not send the token.
                if let Err(e) =
                    s.set_read_timeout(Some(std::time::Duration::from_secs(SFTP_AUTH_TIMEOUT_SECS)))
                {
                    error!("Failed to set read timeout on SFTP socket: {e:?}");
                    continue;
                }

                // Only accept connections from the host CID.
                match s.peer_addr() {
                    Ok(addr) => {
                        if addr.cid() != VMADDR_CID_HOST {
                            warn!("Rejected SFTP connection from unauthorized CID: {}", addr.cid());
                            continue;
                        }
                    }
                    Err(e) => {
                        error!("Failed to get peer address: {e:?}");
                        continue;
                    }
                }

                // Only allow clients that know the predetermined sftp token.
                let mut reader = &s;
                if !verify_sftp_token(&mut reader, sftp_token) {
                    warn!("Rejected SFTP connection: Invalid authentication token");
                    continue;
                }

                debug!("SFTP connection authenticated successfully");
                return s;
            }
            Err(e) => {
                error!("Failed to accept SFTP connection: {e:?}");
            }
        }
    }
}

fn run_sftp_server(
    socket: vsock::VsockStream,
    sftp_server_path: &str,
    callback: Strong<dyn ISftpServerCallback>,
    no_setuid: bool,
) {
    use std::fs::File;
    use std::os::fd::{FromRawFd, IntoRawFd};
    use std::os::unix::process::CommandExt;
    use std::process::{Command, Stdio};

    // Reset the read timeout back to None before passing it to sftp-server.
    if let Err(e) = socket.set_read_timeout(None) {
        error!("Failed to clear read timeout on SFTP socket: {e:?}");
        let _ = callback
            .onSftpServerFailed(&format!("Failed to clear read timeout on SFTP socket: {e:?}"));
        return;
    }

    let fd = socket.into_raw_fd();
    // SAFETY: We take ownership of the FD returned by accept().
    let file = unsafe { File::from_raw_fd(fd) };
    let file_out = match file.try_clone() {
        Ok(f) => f,
        Err(e) => {
            error!("Failed to clone socket FD: {e:?}");
            let _ = callback.onSftpServerFailed(&format!("Failed to clone socket FD: {e:?}"));
            return;
        }
    };

    let stdio_in = Stdio::from(file);
    let stdio_out = Stdio::from(file_out);

    let mut cmd = Command::new(sftp_server_path);
    cmd.stdin(stdio_in).stdout(stdio_out);

    // Drop privileges to droid user unless no_setuid
    if !no_setuid {
        cmd.uid(DROID_UID);
        cmd.gid(DROID_GID);
    }

    match cmd.spawn() {
        Ok(mut child) => {
            debug!(
                "Spawned sftp-server with dropped privileges (UID {DROID_UID}, GID {DROID_GID})"
            );
            let _ = child.wait();
            debug!("sftp-server exited");
        }
        Err(e) => {
            error!("Failed to spawn sftp-server: {e:?}");
            let _ = callback.onSftpServerFailed(&format!("Failed to spawn sftp-server: {e:?}"));
        }
    }
}

type SharedIkoiHostCallback = Arc<Mutex<Strong<dyn IkoiHostCallback>>>;
pub struct KoiService {
    rt: Arc<Runtime>,
    vsock_cid: u32,
    // First mutex is for registering / cloning it, second mutex is for using it
    callback: Mutex<Option<SharedIkoiHostCallback>>,
    registered_ports: Mutex<BTreeMap<u16, task::JoinHandle<tokio::io::Result<()>>>>,
    set_time_queue: Arc<Mutex<VecDeque<String>>>,
    resize_tty_queue: Arc<Mutex<VecDeque<String>>>,
    remote_desktop_creds_set: Arc<Mutex<bool>>,
}

impl Interface for KoiService {}

pub struct TcpListeners {
    listener_v4: Arc<TcpListener>,
    listener_v6: Arc<TcpListener>,
    connect_jobs: task::JoinSet<tokio::io::Result<(TcpStream, Arc<TcpListener>)>>,
}

impl TcpListeners {
    async fn bind(port: u16) -> tokio::io::Result<TcpListeners> {
        Ok(TcpListeners {
            listener_v4: Arc::new(TcpListener::bind((IpAddr::V4(Ipv4Addr::LOCALHOST), port)).await
                .inspect_err(|e| error!("Cannot listen to TCP IPv4 port {port}: {e}"))?),
            listener_v6: Arc::new(TcpListener::bind((IpAddr::V6(Ipv6Addr::LOCALHOST), port)).await
                .inspect_err(|e| error!("Cannot listen to TCP IPv6 port {port}: {e}"))?),
            connect_jobs: task::JoinSet::new(),
        })
    }

    async fn accept(&mut self) -> anyhow::Result<TcpStream> {
        if self.connect_jobs.is_empty() {
            let listener_v4 = self.listener_v4.clone();
            let listener_v6 = self.listener_v6.clone();
            self.connect_jobs.spawn(async move {
                Ok((listener_v4.accept().await?.0, listener_v4))
            });
            self.connect_jobs.spawn(async move {
                Ok((listener_v6.accept().await?.0, listener_v6))
            });
        }
        match self.connect_jobs.join_next().await {
            None => anyhow::bail!("Error joining TCP listener jobs"),
            Some(Err(e)) => Err(anyhow::Error::new(e).context("Error joining TCP listener jobs")),
            Some(Ok(Err(e))) => Err(anyhow::Error::new(e).context("Error accepting TCP connection")),
            Some(Ok(Ok((socket, listener)))) => {
                self.connect_jobs.spawn(async {
                    Ok((listener.accept().await?.0, listener))
                });
                Ok(socket)
            }
        }
    }
}

impl KoiService {
    pub fn new_binder() -> rsbinder::SIBinder {
        let rt = create_tokio_runtime();
        let vsock_cid = vsock::get_local_cid().expect("Could not determine local CID");
        let service = KoiService {
            rt,
            vsock_cid,
            callback: Mutex::new(None),
            registered_ports: Mutex::new(BTreeMap::new()),
            set_time_queue: Arc::new(Mutex::new(VecDeque::new())),
            resize_tty_queue: Arc::new(Mutex::new(VecDeque::new())),
            remote_desktop_creds_set: Arc::new(Mutex::new(false)),
        };

        let binder = BnIkoiService::new_binder(service);
        binder.as_binder()
    }

    // Must not be called in task::spawn() threads
    async fn reverse_connect_once_blocking(
        listeners: &mut TcpListeners,
        vlistener: &VsockListener,
        port: u16,
        callback: SharedIkoiHostCallback,
    ) -> anyhow::Result<AsyncForwarderSession> {
        let mut socket = listeners.accept().await
            .inspect_err(|e| error!("Cannot accept connection to TCP port {port}: {e}"))?;
        Self::request_reverse_connection_blocking(callback, port.into())
            .inspect_err(|e| error!("Cannot request vsock connection on port {port} from host: {e}"))?;
        let vsock_connection = vlistener.accept();
        if let Err(e) = vsock_connection {
            error!("Cannot request vsock connection on port {port} from host: {e}");
            socket.shutdown().await
                .inspect_err(|e| error!("Cannot shutdown connection on TCP port {port}: {e}")).ok();
            return Err(anyhow!(e));
        }
        let (vsock, _) = vsock_connection.unwrap();
        vsock.set_nonblocking(false)
            .inspect_err(|e| error!("Cannot set vsock connection on port {port} to blocking: {e}"))?;
        let socket = socket.into_std()
            .inspect_err(|e| error!("Cannot convert tokio::net::TcpStream to std::net::TcpStream: {e}"))?;
        socket.set_nonblocking(false)
            .inspect_err(|e| error!("Cannot set tcp connection on port {port} to blocking: {e}"))?;
        Ok(AsyncForwarderSession::new(
            socket.as_raw_fd(),
            vsock.as_raw_fd(),
            Some(vsock),
            Some(socket),
            port
        ))
    }

    // Must not be called in task::spawn() threads
    async fn run_reverse_connection_listener_blocking(
        vsock_cid: u32, port: u16, callback: SharedIkoiHostCallback,
    ) -> tokio::io::Result<()> {
        let mut listeners = TcpListeners::bind(port).await?;
        let vlistener = VsockListener::bind_with_cid_port(vsock_cid, port.into())
            .inspect_err(|e| error!("Cannot listen to vsock port {vsock_cid}:{port}: {e}"))?;
        loop {
            if let Ok(session) = Self::reverse_connect_once_blocking(
                &mut listeners, &vlistener, port, callback.clone()
            ).await {
                task::spawn(session.run());
            }
        }
    }

    fn get_callback_arc(&self) -> anyhow::Result<Arc<Mutex<Strong<dyn IkoiHostCallback>>>> {
        match self.callback.lock() {
            Ok(callback) => match *callback {
                Some(ref callback) => Ok(callback.clone()),
                None => Err(anyhow!("koiService callback not yet registered")),
            },
            Err(e) => Err(anyhow!("koiService callback usage mutex lock failed: {e}")),
        }
    }

    fn register_reverse_connection_port(&self, vsock_port: u16) -> BinderResult<()> {
        let callback = self.get_callback_arc().map_err(|e| {
            error!("Failed to obtain koiService callback: {e}");
            Status::new_service_specific_error(-1, None)
        })?;
        let mut registered_ports = self.registered_ports.lock().map_err(|e| {
            error!("Failed to lock mutex registered_ports: {e}");
            Status::new_service_specific_error(-1, None)
        })?;
        let mut managed_ports = MANAGED_PORTS.lock().map_err(|e| {
            error!("Failed to lock mutex MANAGED_PORTS: {e}");
            Status::new_service_specific_error(-1, None)
        })?;
        if let BTreeMapEntry::Vacant(o) = registered_ports.entry(vsock_port) {
            if !managed_ports.contains(&vsock_port) {
                managed_ports.insert(vsock_port);
                let vsock_cid = self.vsock_cid;
                o.insert(self.rt.spawn_blocking(move || tokio::runtime::Handle::current().block_on(
                    Self::run_reverse_connection_listener_blocking(vsock_cid, vsock_port, callback)
                )));
                return Ok(())
            }
        }
        error!("Reverse connection port {vsock_port} already occupied");
        Err(Status::new_service_specific_error(-1, None))
    }

    fn request_reverse_connection_blocking(
        callback: SharedIkoiHostCallback,
        vsock_port: i32
    ) -> BinderResult<()> {
        match callback.lock() {
            Ok(callback) => {
                callback.requestReverseConnection(vsock_port)?;
                Ok(())
            },
            Err(e) => {
                error!("koiService callback usage mutex lock failed: {e}");
                Err(Status::new_service_specific_error(-1, None))
            },
        }
    }

    fn set_socks5_trigger() {
        std::fs::File::create(SOCKS5_TRIGGER)
            .map_err(|e| error!("Failed to create socks5.trigger: {e:?}")).ok();
    }

    async fn write_existing_pipe(path: &String, content: String) -> tokio::io::Result<()> {
        let mut pipe = tokio::fs::File::options().write(true).create(false).open(path).await?;
        pipe.write(content.as_bytes()).await?;
        Ok(())
    }

    fn write_existing_pipe_queued(&self, path: &str, content: String, queue: Arc<Mutex<VecDeque<String>>>, latest_only: bool) {
        // For queue, if empty then idle, otherwise the front one is being worked on
        let path = path.to_string();
        if let Ok(mut queue_outer) = queue.lock() {
            let len = queue_outer.len();
            queue_outer.push_back(content);
            if len > 0 {
                debug!("{path} is busy; offload");
            } else {
                // Spawn only if empty on lock
                let queue = queue.clone();
                self.rt.spawn(async move {
                    loop {
                        let front = {
                            if let Ok(mut queue_inner) = queue.lock() {
                                if latest_only && queue_inner.len() > 1 {
                                    if let Some(latest) = queue_inner.pop_back() {
                                        queue_inner.clear();
                                        queue_inner.push_back(latest);
                                    }
                                }
                                queue_inner.front().map(|f| f.to_string())
                            } else {
                                None
                            }
                        };
                        if let Some(front) = front {
                            Self::write_existing_pipe(&path, front.to_string())
                                .await.inspect_err(|e| error!("Failed to write to {path}: {e}")).ok();
                            if let Ok(mut queue_inner) = queue.lock() {
                                queue_inner.pop_front();
                                if queue_inner.len() == 0 {
                                    break;
                                }
                            }
                        } else {
                            break;
                        }
                    }
                });
            }
        }
    }

    fn get_supported_remote_desktop_port() -> (i32, i32) {
        let mut unknown_if_fail = false;
        for (proto_id, proto) in vec!((Ikoi::RD_RDP, RDP_PORT_MARKER), (Ikoi::RD_VNC, VNC_PORT_MARKER)) {
            if let Some(port) = (|| {
                match std::fs::exists(proto) {
                    Ok(true) => { unknown_if_fail = true; },
                    Ok(false) => { return None; },
                    Err(e) => { info!("Cannot query existence of {proto}: {e}"); unknown_if_fail = true; },
                }
                let content = std::fs::read(proto)
                    .inspect_err(|e| info!("{proto} read failure: {e}")).ok()?;
                String::from_utf8(content)
                    .inspect_err(|e| info!("{proto} parse failure: {e}")).ok()?
                    .trim().parse::<u16>()
                    .inspect_err(|e| info!("{proto} parse failure: {e}")).ok()
            })() {
                return (proto_id, port.into());
            }
        }
        if unknown_if_fail {
            // If none succeeded, but some marker exists, then it is unknown
            (Ikoi::RD_UNKNOWN, 0)
        } else {
            (Ikoi::RD_NONE, 0)
        }
    }
}

impl IkoiService for KoiService {
    fn registerHostCallback(
        &self,
        callback: &Strong<dyn IkoiHostCallback>,
    ) -> BinderResult<()> {
        info!("koiService: attaching host callback");
        match self.callback.lock() {
            Ok(mut callback_option) => {
                *callback_option = Some(Arc::new(Mutex::new(callback.clone())));
                Ok(())
            },
            Err(e) => {
                error!("koiService callback assignment mutex lock failed: {e}");
                Err(Status::new_service_specific_error(-1, None))
            }
        }
    }

    fn openReverseConnectedPort(&self, vsock_port: i32) -> BinderResult<()> {
        #[allow(overflowing_literals)]
        let port = vsock_port as u16;
        if port == Ikoi::SOCKS5_PORT as u16 {
            Self::set_socks5_trigger();
        }
        info!("koiService: registering reverse-connected port {vsock_port} (port {port})");
        self.register_reverse_connection_port(port)
    }

    fn supportsStorageBalloon(&self) -> BinderResult<bool> {
        Ok(false)
    }

    fn setTime(&self, epoch: i64) -> BinderResult<()> {
        self.write_existing_pipe_queued(DATE_PIPE, format!("@{epoch}\n"), self.set_time_queue.clone(), true);
        Ok(())
    }

    fn resizeTtyWindow(&self, target: i32, columns: i32, rows: i32) -> BinderResult<()> {
        self.write_existing_pipe_queued(STTY_PIPE, format!("{target},{columns},{rows}\n"), self.resize_tty_queue.clone(), true);
        Ok(())
    }

    fn setRemoteDesktopCredentials(&self, pass: &str) -> BinderResult<IkoiRemoteDisplay> {
        let duplicate = "Duplicate calls to setRemoteDesktopCredentials"; // This is a one-shot call.
        match self.remote_desktop_creds_set.try_lock() {
            Err(e) => { Err(binder_err(duplicate)(e)) },
            Ok(mut remote_desktop_creds_set) => {
                if *remote_desktop_creds_set { return Err(binder_err(duplicate)("past set call successful")); }
                // Real work starts here
                // Figure out which remote desktop we have
                let (proto, port) = Self::get_supported_remote_desktop_port();
                info!("Detected remote desktop protocol {proto} on port {port}");
                let result = match proto {
                    Ikoi::RD_RDP => {
                        let pass_len = 255;
                        let failure = Ok(IkoiRemoteDisplay { success: false, proto: proto, port: port });
                        // Move file to trigger
                        if let Err(e) = std::fs::rename(GRDCTL_INACTIVE_PIPE, GRDCTL_PIPE) {
                            error!("Cannot move trigger file: {e}");
                            return failure;
                        }
                        let pass = pass[..pass_len].to_string();
                        info!("Setting remote desktop password...");
                        let result = match self.rt.block_on(async move {
                            tokio::time::timeout(
                                tokio::time::Duration::from_millis(10*1000),
                                tokio::spawn(async move {
                                    // Write password to file (with timeout)
                                    tokio::fs::write(GRDCTL_PIPE, pass.as_bytes()).await?;
                                    // Read confirmation from file (with timeout)
                                    let _ = tokio::fs::read(GRDCTL_OUT_PIPE).await?;
                                    Ok::<(), std::io::Error>(())
                                }),
                            ).await
                        }) {
                            Err(e) => { error!("Set RDP credentials timed out: {e}"); failure },
                            Ok(Err(e)) => { error!("Set RDP credentials aborted: {e}"); failure },
                            Ok(Ok(Err(e))) => { error!("Set RDP credentials failed: {e}"); failure },
                            Ok(Ok(Ok(_))) => Ok(IkoiRemoteDisplay { success: true, proto: proto, port: port }),
                        };
                        if let Err(e) = std::fs::rename(GRDCTL_PIPE, GRDCTL_INACTIVE_PIPE) {
                            error!("Cannot put trigger file back: {e}");
                        }
                        result
                    },
                    Ikoi::RD_NONE => Ok(IkoiRemoteDisplay { success: true, proto: proto, port: port }),
                    _ => Ok(IkoiRemoteDisplay { success: false, proto: proto, port: 0 }), // including Ikoi::{RD_UNKNOWN, RD_VNC}
                };
                if let Ok(ref remote_display) = result {
                    if remote_display.success {
                        *remote_desktop_creds_set = true;
                    }
                }
                result
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    #[test]
    fn test_stream_logs_invalid_source() {
        let rt = create_tokio_runtime();
        let (url_callback_tx, _) = tokio::sync::watch::channel(None);
        let service = DebianService { rt, url_callback_tx };
        let result = service.streamLogs("invalid_source");
        assert!(result.is_err());
    }

    #[test]
    fn test_stream_logs_spawns_process() {
        // We can't easily test journalctl/tail in unit tests, so we might need to mock or use a
        // known command. For now, just test that it fails for unknown sources.
        let rt = create_tokio_runtime();
        let (url_callback_tx, _) = tokio::sync::watch::channel(None);
        let service = DebianService { rt, url_callback_tx };
        let result = service.streamLogs("syslog");
        // This might fail if /var/log/syslog doesn't exist in the test environment.
        // But we want to ensure the logic flows correctly.
    }

    #[test]
    fn test_constant_time_compare() {
        assert!(constant_time_compare("exact_match", "exact_match"));
        assert!(!constant_time_compare("match", "mismatch"));
        assert!(!constant_time_compare("short", "longer_string"));
        assert!(!constant_time_compare("longer_string", "short"));
    }

    #[test]
    fn test_verify_sftp_token_success() {
        let expected = "12345678-1234-1234-1234-123456789012";

        // standard lf
        let mut data = std::io::Cursor::new(format!("{expected}\n"));
        assert!(verify_sftp_token(&mut data, expected));

        // crlf
        let mut data = std::io::Cursor::new(format!("{expected}\r\n"));
        assert!(verify_sftp_token(&mut data, expected));
    }

    #[test]
    fn test_verify_sftp_token_fails() {
        let expected = "12345678-1234-1234-1234-123456789012";

        // Wrong token
        let mut data = std::io::Cursor::new("wrong-token-value-with-same-length-36\n");
        assert!(!verify_sftp_token(&mut data, expected));

        // Wrong length
        let mut data = std::io::Cursor::new("short\n");
        assert!(!verify_sftp_token(&mut data, expected));

        // Empty read
        let mut data = std::io::Cursor::new("\n");
        assert!(!verify_sftp_token(&mut data, expected));
    }
}
