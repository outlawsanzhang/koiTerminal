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

//! JNI bridge for SFTP client integration in Terminal app.
//!
//! Utilizes a single, globally shared `OnceLock`-managed Tokio multithreaded `Runtime` to run all
//! async operations. Methods are safe to run concurrently across different threads.
//!
//! Once [nativeInit] is called with a raw socket file descriptor, this library assumes full
//! ownership of the file descriptor. It is guaranteed to close the socket under all conditions
//! (successful startup, failure during handshake, or timeout).
//!
//! Successful connection creates a heap-allocated `SftpState` struct. The raw pointer is returned
//! to Java. When receiving the pointer back from Java on close, the heap-allocated `SftpState`
//! struct should also be deallocated.

use futures::stream::StreamExt;
use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jbyteArray, jint, jlong};
use openssh_sftp_client::{Sftp, SftpOptions};
use std::os::fd::{FromRawFd, OwnedFd};
use std::sync::{Arc, OnceLock};
use tokio::io::AsyncWriteExt;
use tokio::net::UnixStream;
use tokio::runtime::Runtime;

const SFTP_OP_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(5);
const GUEST_HOME_DIR: &str = "/home/droid";

const TOKIO_WORKER_THREADS: usize = 4;
const FLATBUFFER_DEFAULT_CAPACITY: usize = 1024;

// The following lints are allowed for the FlatBuffer compiler (flatc) auto-generated code,
// which is included at build time. We cannot modify the generated code, so style, clippy,
// and toolchain-compatibility warnings/errors are silenced here.
#[allow(warnings)]
#[allow(clippy::all)]
#[allow(unsafe_op_in_unsafe_fn)]
#[allow(mismatched_lifetime_syntaxes)]
mod file_info_generated {
    include!(concat!(env!("OUT_DIR"), "/file_info_generated.rs"));
}
use file_info_generated::com::android::virtualization::koiterminal as fb;
struct SftpState {
    sftp: Sftp,
    active_transfers:
        std::sync::Mutex<std::collections::HashMap<u64, tokio::sync::oneshot::Sender<()>>>,
}

#[derive(Debug)]
enum SftpClientError {
    Sftp(openssh_sftp_client::Error),
    Io(std::io::Error),
    Security(String),
    Timeout(String),
}

impl std::fmt::Display for SftpClientError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SftpClientError::Sftp(e) => write!(f, "SFTP error: {}", e),
            SftpClientError::Io(e) => write!(f, "IO error: {}", e),
            SftpClientError::Security(msg) => write!(f, "SecurityException: {}", msg),
            SftpClientError::Timeout(msg) => write!(f, "Timeout: {}", msg),
        }
    }
}

impl std::error::Error for SftpClientError {}

impl From<openssh_sftp_client::Error> for SftpClientError {
    fn from(e: openssh_sftp_client::Error) -> Self {
        SftpClientError::Sftp(e)
    }
}

impl From<std::io::Error> for SftpClientError {
    fn from(e: std::io::Error) -> Self {
        SftpClientError::Io(e)
    }
}

fn get_runtime() -> &'static Runtime {
    static RUNTIME: OnceLock<Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(TOKIO_WORKER_THREADS)
            .thread_name("sftp-worker")
            .enable_all()
            .build()
            .expect("Failed to build Tokio multi-threaded runtime")
    })
}

fn throw_io_exception(env: &mut JNIEnv, msg: String) {
    if let Err(e) = env.throw_new("java/io/IOException", msg) {
        log::error!("Failed to throw IOException: {:?}", e);
    }
}

/// TransferGuard is an RAII guard that manages the registration of an active transfer's
/// cancellation channel. Upon creation, it registers the oneshot sender in the client's active
/// transfers map. When dropped (even during panics or early returns), it automatically removes the
/// registration, ensuring safe, leak-free cleanup of the cancellation channel.
struct TransferGuard<'a> {
    state: &'a SftpState,
    transfer_id: u64,
}

impl<'a> TransferGuard<'a> {
    fn register(
        state: &'a SftpState,
        transfer_id: u64,
        tx: tokio::sync::oneshot::Sender<()>,
    ) -> Self {
        let mut transfers = state.active_transfers.lock().unwrap();
        transfers.insert(transfer_id, tx);
        Self { state, transfer_id }
    }
}

impl<'a> Drop for TransferGuard<'a> {
    fn drop(&mut self) {
        let mut transfers = self.state.active_transfers.lock().unwrap();
        transfers.remove(&self.transfer_id);
    }
}

/// Duplicates the provided raw file descriptor and wraps it in a Tokio File.
///
/// # Safety
/// * `fd` must be a valid, open file descriptor. The caller retains ownership of `fd` and must
///   ensure it remains open and valid for the duration of this function call.
fn duplicate_and_wrap_fd(env: &mut JNIEnv, fd: jint) -> Option<tokio::fs::File> {
    if fd < 0 {
        let _ = env.throw_new("java/lang/IllegalArgumentException", "Invalid file descriptor");
        return None;
    }
    // Duplicate FD to prevent double-close and recycling races, setting close-on-exec flag.
    // SAFETY: Calling fcntl with a validated fd and F_DUPFD_CLOEXEC is safe and returns
    // a new file descriptor with close-on-exec set.
    let dup_fd = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
    if dup_fd < 0 {
        throw_io_exception(
            env,
            format!("Failed to duplicate fd: {}", std::io::Error::last_os_error()),
        );
        return None;
    }
    // SAFETY: dup_fd is a valid, unique file descriptor newly created by fcntl,
    // transferring exclusive ownership of this descriptor copy to us. OwnedFd
    // takes responsibility to close it when dropped.
    let owned_fd = unsafe { OwnedFd::from_raw_fd(dup_fd) };
    let std_file = std::fs::File::from(owned_fd);
    Some(tokio::fs::File::from_std(std_file))
}

async fn run_cancellable_copy<R, W>(
    reader: R,
    writer: W,
    rx: tokio::sync::oneshot::Receiver<()>,
) -> std::io::Result<u64>
where
    R: tokio::io::AsyncRead,
    W: tokio::io::AsyncWrite,
{
    tokio::pin!(reader);
    tokio::pin!(writer);
    let copy_future = tokio::io::copy(&mut reader, &mut writer);

    let res = tokio::select! {
        r = copy_future => r,
        _ = rx => {
            Err(std::io::Error::new(std::io::ErrorKind::Interrupted, "Transfer cancelled"))
        }
    };

    if res.is_ok() {
        writer.shutdown().await?;
    }
    res
}

fn open_vm_file(
    env: &mut JNIEnv<'_>,
    state: &SftpState,
    runtime: &tokio::runtime::Runtime,
    path_str: &str,
    is_write: bool,
) -> Option<openssh_sftp_client::file::File> {
    runtime
        .block_on(async {
            tokio::time::timeout(SFTP_OP_TIMEOUT, async {
                let mut fs = state.sftp.fs();
                let canonical = canonicalize_and_validate_path(&mut fs, path_str).await?;
                if is_write {
                    state.sftp.create(canonical).await.map_err(SftpClientError::from)
                } else {
                    state.sftp.open(canonical).await.map_err(SftpClientError::from)
                }
            })
            .await
            .map_err(|_| SftpClientError::Timeout("Timeout opening file".to_string()))
            .and_then(|res| res)
        })
        .map_err(|e| {
            log::error!("Failed to validate/open file: {:?}", e);
            match e {
                SftpClientError::Security(msg) => {
                    let _ = env.throw_new("java/lang/SecurityException", msg);
                }
                SftpClientError::Sftp(openssh_sftp_client::error::Error::SftpError(
                    openssh_sftp_client::error::SftpErrorKind::NoSuchFile,
                    _,
                )) => {
                    let _ = env.throw_new("java/io/FileNotFoundException", "File not found");
                }
                _ => {
                    throw_io_exception(env, format!("Failed to open file: {}", e));
                }
            }
        })
        .ok()
}

fn execute_copy<R, W>(
    env: &mut JNIEnv<'_>,
    state: &SftpState,
    runtime: &tokio::runtime::Runtime,
    transfer_id: jlong,
    reader: R,
    writer: W,
    op_name: &str,
) where
    R: tokio::io::AsyncRead,
    W: tokio::io::AsyncWrite,
{
    // Register cancellation channel using RAII Guard
    let (tx, rx) = tokio::sync::oneshot::channel();
    let _guard = TransferGuard::register(state, transfer_id as u64, tx);

    let copy_result = runtime.block_on(async { run_cancellable_copy(reader, writer, rx).await });

    match copy_result {
        Ok(bytes) => {
            log::info!("Successfully executed {} of {} bytes", op_name, bytes);
        }
        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {
            log::info!("{} transfer cancelled cleanly", op_name);
        }
        Err(e) => {
            log::error!("Error executing {}: {:?}", op_name, e);
            throw_io_exception(env, format!("Failed to {} file", op_name));
        }
    }
}

fn parse_jstring(env: &mut JNIEnv<'_>, jstr: &JString<'_>, err_msg: &str) -> Option<String> {
    match env.get_string(jstr) {
        Ok(s) => Some(s.into()),
        Err(e) => {
            throw_io_exception(env, format!("{}: {:?}", err_msg, e));
            None
        }
    }
}

/// Helper to extract the native state, path string, and Tokio runtime.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
/// * The caller must ensure that the memory pointed to by `ptr` remains allocated and is not
///   concurrently freed (e.g., by a concurrent call to `nativeClose`) during this execution.
unsafe fn setup_jni_context(
    env: &mut JNIEnv<'_>,
    ptr: jlong,
    path: &JString<'_>,
) -> Option<(&'static SftpState, String, &'static Runtime)> {
    if ptr == 0 {
        throw_io_exception(env, "Null native pointer".to_string());
        return None;
    }
    let raw = ptr as *const SftpState;
    // SAFETY: The caller guarantees `ptr` points to an initialized `SftpState` valid for reads
    // (complying with the function's safety preconditions).
    let state = unsafe { &*raw };

    let path_str = parse_jstring(env, path, "Invalid path string")?;

    let runtime = get_runtime();

    Some((state, path_str, runtime))
}

fn throw_jni_exception(env: &mut JNIEnv<'_>, err: SftpClientError, op_name: &str) {
    match &err {
        SftpClientError::Security(_) => {
            log::error!("Failed to {}: Security exception", op_name)
        }
        SftpClientError::Timeout(_) => log::error!("Failed to {}: Timeout", op_name),
        SftpClientError::Io(_) => log::error!("Failed to {}: IO error", op_name),
        SftpClientError::Sftp(_) => log::error!("Failed to {}: SFTP error", op_name),
    }
    match err {
        SftpClientError::Security(msg) => {
            let _ = env.throw_new("java/lang/SecurityException", msg);
        }
        SftpClientError::Timeout(msg) => {
            throw_io_exception(env, msg);
        }
        SftpClientError::Io(e) => {
            throw_io_exception(env, e.to_string());
        }
        SftpClientError::Sftp(e) => {
            throw_io_exception(env, format!("Failed to {}: {}", op_name, e));
        }
    }
}

fn handle_jni_result(
    env: &mut JNIEnv<'_>,
    result: Result<Vec<u8>, SftpClientError>,
    op_name: &str,
) -> jbyteArray {
    match result {
        Ok(bytes) => match env.byte_array_from_slice(&bytes) {
            Ok(arr) => arr.into_raw(),
            Err(_) => {
                throw_io_exception(env, format!("Failed to create JNI byte array for {}", op_name));
                std::ptr::null_mut()
            }
        },
        Err(e) => {
            throw_jni_exception(env, e, op_name);
            std::ptr::null_mut()
        }
    }
}

fn handle_void_result(env: &mut JNIEnv<'_>, result: Result<(), SftpClientError>, op_name: &str) {
    if let Err(e) = result {
        throw_jni_exception(env, e, op_name);
    }
}

fn init_logger() {
    android_logger::init_once(
        android_logger::Config::default()
            .with_tag("avf_sftp_client_jni")
            .with_max_level(log::LevelFilter::Info),
    );
}

/// Initializes the SFTP client by detaching the file descriptor from the provided
/// ParcelFileDescriptor and performing the token-based handshake.
///
/// # Safety
/// * `pfd` must be a valid, non-null Java `ParcelFileDescriptor` object that is active and open.
/// * `token` must be a valid, non-null Java `String`.
/// * Ownership of the underlying file descriptor is transferred to the native layer. The caller
///   must not close or access the descriptor after calling this function.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    pfd: JObject,
    token: JString,
) -> jlong {
    init_logger();
    log::info!("Initializing SFTP client");

    let token_str: String = match env.get_string(&token) {
        Ok(s) => s.into(),
        Err(e) => {
            log::error!("Failed to get token string from JNI: {:?}", e);
            throw_io_exception(&mut env, format!("Failed to get token string: {:?}", e));
            return 0;
        }
    };

    // Detach FD from Java ParcelFileDescriptor
    let fd = match env.call_method(&pfd, "detachFd", "()I", &[]) {
        Ok(val) => match val.i() {
            Ok(fd) => fd,
            Err(e) => {
                log::error!("Failed to convert JValue to Int: {:?}", e);
                throw_io_exception(&mut env, format!("Failed to convert JValue to Int: {:?}", e));
                return 0;
            }
        },
        Err(e) => {
            log::error!("Failed to call detachFd: {:?}", e);
            throw_io_exception(&mut env, format!("Failed to call detachFd: {:?}", e));
            return 0;
        }
    };

    if fd < 0 {
        log::error!("Invalid file descriptor returned from detachFd: {}", fd);
        throw_io_exception(&mut env, format!("Invalid file descriptor: {}", fd));
        return 0;
    }

    // SAFETY: We have verified that `fd` is a valid, open file descriptor newly detached
    // from the Java ParcelFileDescriptor, transferring exclusive ownership to us.
    let owned_fd = unsafe { OwnedFd::from_raw_fd(fd) };

    // Convert to std::os::unix::net::UnixStream
    //
    // NOTE on Address Family Mapping:
    // Although `owned_fd` is an AF_VSOCK socket (not AF_UNIX), we wrap it in Rust's standard
    // `UnixStream`. On Linux, both Unix domain sockets and vsock sockets are stream-oriented
    // and compatible with standard socket read/write operations.
    //
    // Since Rust and Tokio do not provide a native `VsockStream` in their standard library,
    // wrapping the raw vsock FD in `UnixStream` is a pragmatic, zero-boilerplate way to
    // register the socket with Tokio's epoll-based reactor, enabling high-performance async I/O.
    let std_stream = std::os::unix::net::UnixStream::from(owned_fd);

    if let Err(e) = std_stream.set_nonblocking(true) {
        log::error!("Failed to set non-blocking: {:?}", e);
        throw_io_exception(&mut env, format!("Failed to set non-blocking: {:?}", e));
        return 0; // std_stream is dropped and closed here
    }

    let runtime = get_runtime();

    enum InitError {
        Io(std::io::Error),
        Sftp(openssh_sftp_client::Error),
        Timeout(tokio::time::error::Elapsed),
    }

    let sftp = runtime.block_on(async {
        let stream = match UnixStream::from_std(std_stream) {
            Ok(s) => s,
            Err(e) => return Err(InitError::Io(e)),
        };

        let (reader, mut writer) = stream.into_split();

        let handshake_future = async {
            let token_bytes = format!("{}\n", token_str);
            writer.write_all(token_bytes.as_bytes()).await?;
            writer.flush().await?;
            Sftp::new(writer, reader, SftpOptions::default()).await
        };

        match tokio::time::timeout(SFTP_OP_TIMEOUT, handshake_future).await {
            Ok(Ok(s)) => Ok(s),
            Ok(Err(e)) => Err(InitError::Sftp(e)),
            Err(e) => Err(InitError::Timeout(e)),
        }
    });

    match sftp {
        Ok(s) => {
            log::info!("SFTP client connected successfully");
            let state = Arc::new(SftpState {
                sftp: s,
                active_transfers: std::sync::Mutex::new(std::collections::HashMap::new()),
            });
            Arc::into_raw(state) as jlong
        }
        Err(InitError::Io(e)) => {
            log::error!("Failed to create Tokio UnixStream: {:?}", e);
            throw_io_exception(&mut env, format!("Failed to create Tokio UnixStream: {:?}", e));
            0
        }
        Err(InitError::Sftp(e)) => {
            log::error!("Failed to create SFTP client during handshake: {:?}", e);
            throw_io_exception(
                &mut env,
                format!("Failed to create SFTP client during handshake: {:?}", e),
            );
            0
        }
        Err(InitError::Timeout(_)) => {
            log::error!("SFTP client handshake timed out");
            throw_io_exception(&mut env, "SFTP client handshake timed out".to_string());
            0
        }
    }
}

/// Closes the SFTP client and releases all associated native resources.
///
/// # Safety
/// * `ptr` must be a valid pointer pointing to an initialized `SftpState` that is valid for reads.
/// * `ptr` must have been originally allocated by `nativeInit` (as a raw `Arc<SftpState>` pointer)
///   because this function reconstructs the `Arc` to drop and deallocate it.
/// * This function must only be called **once** per pointer to prevent a double-free of the `Arc`.
/// * The caller must ensure no other threads are concurrently invoking JNI methods with this
///   pointer when it is closed.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) {
    if ptr != 0 {
        log::info!("Closing SFTP client (ptr={})", ptr);
        // SAFETY: The pointer was generated using Arc::into_raw in nativeInit.
        // Reconstruct the Arc and let it drop.
        unsafe {
            // _state is dropped here, which decrements the Arc reference count.
            // If this was the last reference, SftpState will be dropped, closing the connection.
            let _state = Arc::from_raw(ptr as *const SftpState);
        }
    }
}

async fn canonicalize_and_validate_path(
    fs: &mut openssh_sftp_client::fs::Fs,
    path: &str,
) -> Result<std::path::PathBuf, SftpClientError> {
    let canonical = fs.canonicalize(path).await?;
    let home_dir = std::path::Path::new(GUEST_HOME_DIR);
    if !canonical.starts_with(home_dir) {
        return Err(SftpClientError::Security("Path traversal attempt detected".to_string()));
    }
    Ok(canonical)
}

async fn canonicalize_and_validate_parent_path(
    fs: &mut openssh_sftp_client::fs::Fs,
    path_str: &str,
) -> Result<std::path::PathBuf, SftpClientError> {
    let path = std::path::Path::new(path_str);
    let parent = path
        .parent()
        .ok_or_else(|| SftpClientError::Security("Invalid path: no parent".to_string()))?;
    let file_name = path
        .file_name()
        .ok_or_else(|| SftpClientError::Security("Invalid path: no file name".to_string()))?;
    let file_name_str = file_name
        .to_str()
        .ok_or_else(|| SftpClientError::Security("Invalid path encoding".to_string()))?;

    if file_name_str == "."
        || file_name_str == ".."
        || file_name_str.contains('/')
        || file_name_str.contains('\\')
    {
        return Err(SftpClientError::Security("Invalid file name component".to_string()));
    }

    let parent_str = parent
        .to_str()
        .ok_or_else(|| SftpClientError::Security("Invalid parent path encoding".to_string()))?;
    let canonical_parent = canonicalize_and_validate_path(fs, parent_str).await?;

    Ok(canonical_parent.join(file_name))
}
/// Lists the contents of the directory at the given path, returning a serialized FileInfoList
/// FlatBuffer byte array.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeListDir(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) -> jbyteArray {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return std::ptr::null_mut(),
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let sftp = &state.sftp;
            let mut fs = sftp.fs();

            // Resolve and validate the path using our helper
            let canonical = canonicalize_and_validate_path(&mut fs, &path_str).await?;

            let entries = fs.open_dir(canonical).await?.read_dir();
            tokio::pin!(entries);

            let mut builder =
                flatbuffers::FlatBufferBuilder::with_capacity(FLATBUFFER_DEFAULT_CAPACITY);
            let mut file_info_offsets = Vec::new();

            while let Some(entry) = entries.next().await {
                let entry = entry?;
                let filename = entry.filename().to_string_lossy().into_owned();

                // Skip "." and ".." to keep the listing clean for DocumentsProvider
                if filename == "." || filename == ".." {
                    continue;
                }

                let metadata = entry.metadata();
                let size = metadata.len().unwrap_or(0);
                let is_dir = metadata.file_type().map(|t| t.is_dir()).unwrap_or(false);
                // Modified time might be None in some SFTP servers, default to 0
                let last_modified = metadata.modified().map(|t| t.into_raw() as u64).unwrap_or(0);

                let name_offset = builder.create_string(&filename);
                let file_info = fb::FileInfo::create(
                    &mut builder,
                    &fb::FileInfoArgs { name: Some(name_offset), size, is_dir, last_modified },
                );
                file_info_offsets.push(file_info);
            }

            let entries_offset = builder.create_vector(&file_info_offsets);
            let list_offset = fb::FileInfoList::create(
                &mut builder,
                &fb::FileInfoListArgs { entries: Some(entries_offset) },
            );

            builder.finish(list_offset, None);
            Ok::<Vec<u8>, SftpClientError>(builder.finished_data().to_vec())
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout listing directory".to_string()))
        .and_then(|res| res)
    });

    handle_jni_result(&mut env, result, "list directory")
}

/// Stats the file at the given path, returning a serialized FileInfo FlatBuffer byte array.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeStat(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) -> jbyteArray {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return std::ptr::null_mut(),
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let sftp = &state.sftp;
            let mut fs = sftp.fs();

            // Resolve and validate the parent path to avoid following symlinks
            let canonical = if path_str == GUEST_HOME_DIR {
                canonicalize_and_validate_path(&mut fs, &path_str).await?
            } else {
                canonicalize_and_validate_parent_path(&mut fs, &path_str).await?
            };

            let metadata = fs.symlink_metadata(canonical).await?;
            let size = metadata.len().unwrap_or(0);
            let is_dir = metadata.file_type().map(|t| t.is_dir()).unwrap_or(false);
            let last_modified = metadata.modified().map(|t| t.into_raw() as u64).unwrap_or(0);

            // Extract the filename from the path
            let filename = std::path::Path::new(&path_str)
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("")
                .to_string();

            let mut builder =
                flatbuffers::FlatBufferBuilder::with_capacity(FLATBUFFER_DEFAULT_CAPACITY);
            let name_offset = builder.create_string(&filename);
            let file_info = fb::FileInfo::create(
                &mut builder,
                &fb::FileInfoArgs { name: Some(name_offset), size, is_dir, last_modified },
            );
            builder.finish(file_info, None);
            Ok::<Vec<u8>, SftpClientError>(builder.finished_data().to_vec())
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout stating file".to_string()))
        .and_then(|res| res)
    });

    // Guard: Intercept and handle the special 'NoSuchFile' case locally
    if let Err(SftpClientError::Sftp(openssh_sftp_client::error::Error::SftpError(
        openssh_sftp_client::error::SftpErrorKind::NoSuchFile,
        _,
    ))) = &result
    {
        return std::ptr::null_mut(); // Return null quietly, bypassing the helper
    }

    handle_jni_result(&mut env, result, "stat file")
}

/// Synchronously reads the contents of the remote file at `path` into the write end of the
/// `fd` descriptor. This method blocks until the read is complete.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
/// * `fd` must be a valid, open file descriptor.
/// * The caller retains ownership of `fd` and is responsible for closing it after this function
///   returns. The caller must ensure that `fd` remains open and valid during the entire execution
///   of this function.
/// * `transfer_id` must be a unique ID managed by the Java/Kotlin side to identify this active
///   transfer for cancellation.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeReadFile(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
    fd: jint,
    transfer_id: jlong,
) {
    let dest = match duplicate_and_wrap_fd(&mut env, fd) {
        Some(file) => file,
        None => return,
    };
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };
    let sftp_file = match open_vm_file(&mut env, state, runtime, &path_str, false) {
        Some(file) => file,
        None => return,
    };
    let compat_file = openssh_sftp_client::file::TokioCompatFile::new(sftp_file);
    execute_copy(&mut env, state, runtime, transfer_id, compat_file, dest, "read");
}

/// Synchronously validates the path and opens/creates the remote file, then streams the local file
/// to it.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
/// * `fd` must be a valid, open file descriptor.
/// * The caller retains ownership of `fd` and is responsible for closing it after this function
///   returns. The caller must ensure that `fd` remains open and valid during the entire execution
///   of this function.
/// * `transfer_id` must be a unique ID managed by the Java/Kotlin side to identify this active
///   transfer for cancellation.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeWriteFile(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
    fd: jint,
    transfer_id: jlong,
) {
    let src = match duplicate_and_wrap_fd(&mut env, fd) {
        Some(file) => file,
        None => return,
    };
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };
    let sftp_file = match open_vm_file(&mut env, state, runtime, &path_str, true) {
        Some(file) => file,
        None => return,
    };
    let compat_file = openssh_sftp_client::file::TokioCompatFile::new(sftp_file);
    execute_copy(&mut env, state, runtime, transfer_id, src, compat_file, "write");
}

/// Cancels an active read or write transfer.
///
/// # Safety
/// * If `ptr` is non-null, it must be a valid pointer pointing to an initialized `SftpState` that
///   is valid for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeCancelTransfer(
    _env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    transfer_id: jlong,
) {
    if ptr == 0 {
        return;
    }
    // SAFETY: The caller guarantees `ptr` points to a valid `SftpState`.
    let state = unsafe { &*(ptr as *const SftpState) };
    let mut transfers = state.active_transfers.lock().unwrap();
    if let Some(tx) = transfers.remove(&(transfer_id as u64)) {
        let _ = tx.send(());
    }
}

/// Creates a directory at the given path.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeCreateDirectory(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let mut fs = state.sftp.fs();
            let canonical = canonicalize_and_validate_parent_path(&mut fs, &path_str).await?;
            fs.create_dir(canonical).await.map_err(SftpClientError::from)
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout creating directory".to_string()))
        .and_then(|res| res)
    });

    handle_void_result(&mut env, result, "create directory");
}

/// Creates (or truncates) a file at the given path.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeCreateFile(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let mut fs = state.sftp.fs();
            let canonical = canonicalize_and_validate_parent_path(&mut fs, &path_str).await?;
            let _file = state.sftp.create(canonical).await?;
            Ok::<(), SftpClientError>(())
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout creating file".to_string()))
        .and_then(|res| res)
    });

    handle_void_result(&mut env, result, "create file");
}

async fn validate_remove_path(
    fs: &mut openssh_sftp_client::fs::Fs,
    path_str: &str,
) -> Result<std::path::PathBuf, SftpClientError> {
    if path_str == GUEST_HOME_DIR {
        return Err(SftpClientError::Security("Cannot remove home directory".to_string()));
    }
    let canonical = canonicalize_and_validate_parent_path(fs, path_str).await?;
    Ok(canonical)
}

/// Removes a directory at the given path.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeRemoveDirectory(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let mut fs = state.sftp.fs();
            let canonical = validate_remove_path(&mut fs, &path_str).await?;
            fs.remove_dir(canonical).await.map_err(SftpClientError::from)
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout removing directory".to_string()))
        .and_then(|res| res)
    });

    handle_void_result(&mut env, result, "remove directory");
}

/// Removes a file at the given path.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeRemoveFile(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, path_str, runtime) = match unsafe { setup_jni_context(&mut env, ptr, &path) } {
        Some(ctx) => ctx,
        None => return,
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let mut fs = state.sftp.fs();
            let canonical = validate_remove_path(&mut fs, &path_str).await?;
            fs.remove_file(canonical).await.map_err(SftpClientError::from)
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout removing file".to_string()))
        .and_then(|res| res)
    });

    handle_void_result(&mut env, result, "remove file");
}

/// Renames a file or directory from `old_path` to `new_path` on the guest VM.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
/// * `old_path` and `new_path` must be valid, non-null Java `JString` objects.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeRename(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    old_path: JString,
    new_path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, old_path_str, runtime) =
        match unsafe { setup_jni_context(&mut env, ptr, &old_path) } {
            Some(ctx) => ctx,
            None => return,
        };

    let new_path_str = match parse_jstring(&mut env, &new_path, "Failed to parse new path string") {
        Some(s) => s,
        None => return,
    };

    let result = runtime.block_on(async {
        tokio::time::timeout(SFTP_OP_TIMEOUT, async {
            let mut fs = state.sftp.fs();
            let old_canonical =
                canonicalize_and_validate_parent_path(&mut fs, &old_path_str).await?;
            let new_canonical =
                canonicalize_and_validate_parent_path(&mut fs, &new_path_str).await?;
            fs.rename(old_canonical, new_canonical).await.map_err(SftpClientError::from)
        })
        .await
        .map_err(|_| SftpClientError::Timeout("Timeout renaming file".to_string()))
        .and_then(|res| res)
    });

    handle_void_result(&mut env, result, "rename");
}

/// Copies a file from `source_path` to `target_path` on the guest VM.
///
/// # Safety
/// * `ptr` must be a valid, non-null pointer pointing to an initialized `SftpState` that is valid
///   for reads.
/// * `source_path` and `target_path` must be valid, non-null Java `JString` objects.
#[no_mangle]
pub extern "system" fn Java_com_android_virtualization_koiterminal_SftpClient_nativeCopyFile(
    mut env: JNIEnv,
    _this: JObject,
    ptr: jlong,
    source_path: JString,
    target_path: JString,
) {
    // SAFETY: The caller guarantees `ptr` is a valid pointer to `SftpState` and that it
    // remains valid for the duration of this call.
    let (state, src_path_str, runtime) =
        match unsafe { setup_jni_context(&mut env, ptr, &source_path) } {
            Some(ctx) => ctx,
            None => return,
        };

    let dst_path_str =
        match parse_jstring(&mut env, &target_path, "Failed to parse target path string") {
            Some(s) => s,
            None => return,
        };

    let result = runtime.block_on(async {
        let mut fs = state.sftp.fs();

        // 1. Initialization/Metadata phase: Open files with a strict 5s timeout
        let (mut src_file, mut dst_file) =
            tokio::time::timeout(SFTP_OP_TIMEOUT, async {
                let src_canonical = canonicalize_and_validate_path(&mut fs, &src_path_str).await?;
                let dst_canonical =
                    canonicalize_and_validate_parent_path(&mut fs, &dst_path_str).await?;
                let src_file = state.sftp.open(src_canonical).await?;
                let dst_file = state.sftp.create(dst_canonical).await?;
                Ok::<
                    (openssh_sftp_client::file::File, openssh_sftp_client::file::File),
                    SftpClientError,
                >((src_file, dst_file))
            })
            .await
            .map_err(|_| SftpClientError::Timeout("Timeout opening files for copy".to_string()))
            .and_then(|res| res)?;

        // 2. Data transfer phase: No absolute timeout to support arbitrary file sizes.
        if state.sftp.support_copy() {
            log::info!("Executing server-side copy");
            src_file.copy_all_to(&mut dst_file).await.map_err(SftpClientError::from)
        } else {
            log::info!("Server-side copy unsupported; falling back to streaming in JNI");
            let src_compat = openssh_sftp_client::file::TokioCompatFile::new(src_file);
            let dst_compat = openssh_sftp_client::file::TokioCompatFile::new(dst_file);
            tokio::pin!(src_compat);
            tokio::pin!(dst_compat);
            tokio::io::copy(&mut src_compat, &mut dst_compat)
                .await
                .map(|_| ())
                .map_err(SftpClientError::from)
        }
    });

    handle_void_result(&mut env, result, "copy file");
}
