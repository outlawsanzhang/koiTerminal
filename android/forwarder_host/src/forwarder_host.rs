// Copyright 2024 The Android Open Source Project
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

// Copied from ChromiumOS with relicensing:
// src/platform2/vm_tools/chunnel/src/bin/chunneld.rs

//! Host-side stream socket forwarder

use std::collections::btree_map::Entry as BTreeMapEntry;
use std::collections::{BTreeMap, BTreeSet, HashMap, VecDeque};
use std::error::Error as stdError;
use std::fmt;
use std::io;
use std::net::{Ipv4Addr, Ipv6Addr, TcpListener};
use std::os::unix::io::{AsRawFd, RawFd};
use std::result;
use std::sync::{Arc, LazyLock, Mutex};

use android_logger::{Config, FilterBuilder};
use forwarder::forwarder::ForwarderSession;
use forwarder::stream::{AsyncBorrowedFdStream};
use jni::objects::{GlobalRef, JClass, JIntArray, JObject, JValue};
use jni::sys::jint;
use jni::{JNIEnv, JavaVM};
use log::{LevelFilter, debug, error, info, warn};
use nix::sys::eventfd::{EfdFlags, EventFd};
use poll_token_derive::PollToken;
use tokio::runtime::Runtime;
use vmm_sys_util::poll::{PollContext, PollToken};

static SHUTDOWN_EVT: LazyLock<EventFd> =
    LazyLock::new(|| EventFd::new().expect("Could not create shutdown eventfd"));

static UPDATE_EVT: LazyLock<EventFd> = LazyLock::new(|| {
    EventFd::from_flags(EfdFlags::EFD_SEMAPHORE).expect("Could not create update eventfd")
});

static UPDATE_QUEUE: LazyLock<Arc<Mutex<VecDeque<u16>>>> =
    LazyLock::new(|| Arc::new(Mutex::new(VecDeque::new())));

static REVCONN_EVT: LazyLock<EventFd> = LazyLock::new(|| {
    EventFd::from_flags(EfdFlags::EFD_SEMAPHORE).expect("Could not create reverse-connect eventfd")
});

static DISCONN_EVT: LazyLock<EventFd> = LazyLock::new(|| {
    EventFd::from_flags(EfdFlags::EFD_SEMAPHORE).expect("Could not create disconnect eventfd")
});

static REVCONN_QUEUE: LazyLock<Arc<Mutex<VecDeque<i32>>>> =
    LazyLock::new(|| Arc::new(Mutex::new(VecDeque::new())));

static DISCONN_QUEUE: LazyLock<Arc<Mutex<VecDeque<RawFd>>>> =
    LazyLock::new(|| Arc::new(Mutex::new(VecDeque::new())));

#[remain::sorted]
#[derive(Debug)]
enum Error {
    JNI(jni::errors::Error),
    LaunchForwarderGuest(jni::errors::Error),
    NoListenerForPort(u16),
    NoRcServiceForPort(i32),
    NoSessionForTag(SessionTag),
    PollContextAdd(vmm_sys_util::errno::Error),
    PollContextDelete(vmm_sys_util::errno::Error),
    PollContextNew(vmm_sys_util::errno::Error),
    PollWait(vmm_sys_util::errno::Error),
    RcsEventRead(nix::Error),
    ShutdownRequested,
    TcpAccept(io::Error),
    TcpListenerPort(io::Error),
    UpdateEventRead(nix::Error),
    VsockConnect(jni::errors::Error),
    VsockDisconnect(jni::errors::Error),
}

type Result<T> = result::Result<T, Error>;

impl fmt::Display for Error {
    #[remain::check]
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        use self::Error::*;

        #[remain::sorted]
        match self {
            JNI(e) => {
                let e_src = e.source();
                write!(f, "JNI error: {e:#?} ({e}), {e_src:#?}")
            },
            LaunchForwarderGuest(e) => write!(f, "failed to launch forwarder_guest {e}"),
            NoListenerForPort(port) => write!(f, "could not find listener for port: {port}"),
            NoRcServiceForPort(port) => write!(f, "could not find reverse-connected service for vsock port: {port:x}"),
            NoSessionForTag(tag) => write!(f, "could not find session for tag: {tag:x}"),
            PollContextAdd(e) => write!(f, "failed to add fd to poll context: {e}"),
            PollContextDelete(e) => write!(f, "failed to delete fd from poll context: {e}"),
            PollContextNew(e) => write!(f, "failed to create poll context: {e}"),
            PollWait(e) => write!(f, "failed to wait for poll: {e}"),
            RcsEventRead(e) => write!(f, "failed to read reverse-connected service eventfd: {e}"),
            ShutdownRequested => write!(f, "shutdown requested during forwarder session creation"),
            TcpAccept(e) => write!(f, "failed to accept tcp: {e}"),
            TcpListenerPort(e) => {
                write!(f, "failed to read local sockaddr for tcp listener: {e}")
            }
            UpdateEventRead(e) => write!(f, "failed to read update eventfd: {e}"),
            VsockConnect(e) => {
                let e_src = e.source();
                write!(f, "failed to connect vsock: {e:#?} ({e}), {e_src:#?}")
            },
            VsockDisconnect(e) => {
                let e_src = e.source();
                write!(f, "failed to disconnect vsock: {e:#?} ({e}), {e_src:#?}")
            },
        }
    }
}

/// A tag that uniquely identifies a particular forwarding session. This has arbitrarily been
/// chosen as the fd of the local (TCP) socket.
type SessionTag = u32;

/// Implements PollToken for chunneld's main poll loop.
#[derive(Clone, Copy, PollToken)]
enum Token {
    Shutdown,
    UpdatePorts,
    ReverseConnect,
    VsockDisconnect,
    Ipv4Listener(u16),
    Ipv6Listener(u16),
    LocalSocket(SessionTag),
    RemoteSocket(SessionTag),
}

/// PortListeners includes all listeners (IPv4 and IPv6) for a given port, and the target
/// container.
struct PortListeners {
    tcp4_listener: TcpListener,
    tcp6_listener: TcpListener,
}

/// SocketFamily specifies whether a socket uses IPv4 or IPv6.
enum SocketFamily {
    Ipv4,
    Ipv6,
}

/// ReverseConnectedService gets connections from vsock
trait ReverseConnectedService {
    /// Returns vsock port
    fn get_vsock_port(&self) -> i32;
    /// Can return a session to run, or just read from it directly. Is responsible for closing fd via DISCONN_*.
    fn on_new_connection(&mut self, fd: RawFd) -> Result<Option<ForwarderSession>>;
}

struct JNIHandler {
    vm: JavaVM,
    cb: GlobalRef,
}

impl JNIHandler {
    fn env<T: FnOnce(jni::errors::Error) -> Error>(&self, err: T) -> Result<JNIEnv<'_>> {
        self.vm.attach_current_thread_as_daemon().map_err(err)
    }

    /// Call hostConnectVsock(Int) through JNI
    #[allow(non_snake_case)]
    fn hostConnectVsock(
        &mut self,
        vsock_port: i32,
    ) -> Result<RawFd> {
        Ok(
            self.env(Error::VsockConnect)?.call_method(
                self.cb.as_obj(),
                "hostConnectVsock",
                "(I)I",
                &[JValue::Int(vsock_port)],
            )
            .map_err(Error::VsockConnect)?
            .i().map_err(Error::VsockConnect)?
            as RawFd
        )
    }

    /// Call hostDisconnectVsock(Int) through JNI
    #[allow(non_snake_case)]
    fn hostDisconnectVsock(
        &mut self,
        fd: RawFd,
    ) -> Result<()> {
        self.env(Error::VsockConnect)?
            .call_method(
                self.cb.as_obj(),
                "hostDisconnectVsock",
                "(I)V",
                #[allow(clippy::unnecessary_cast)]
                &[JValue::Int(fd as i32)],
            )
            .map_err(Error::VsockDisconnect)?;
        Ok(())
    }

    /// Call onForwardingRequestReceived(Int, Int) through JNI
    #[allow(non_snake_case)]
    fn onForwardingRequestReceived(
        &mut self,
        tcp4_port: i32,
        vsock_port: i32,
    ) -> Result<()> {
        self.env(Error::VsockConnect)?
            .call_method(
                self.cb.as_obj(),
                "onForwardingRequestReceived",
                "(II)V",
                &[JValue::Int(tcp4_port), JValue::Int(vsock_port)],
            )
            .map_err(Error::LaunchForwarderGuest)?;
        Ok(())
    }
}

/// ForwarderSessions encapsulates all forwarding state for chunneld.
struct ForwarderSessions {
    listening_ports: BTreeMap<u16, PortListeners>,
    tcp4_forwarders: HashMap<SessionTag, ForwarderSession>,
    reverse_connected_services: BTreeMap<i32, Mutex<Box<dyn ReverseConnectedService + 'static>>>,
    cid: u32,
    jni_h: Arc<Mutex<JNIHandler>>,
    rt: Arc<Runtime>,
}

impl ForwarderSessions {
    /// Creates a new instance of ForwarderSessions.
    fn new<'a>(cid: i32, mut jni_env: JNIEnv<'a>, setup: JObject, jni_cb: JObject<'a>) -> Result<Self> {
        let setup = ForwarderHostSetup::from_java(&mut jni_env, setup)
            .map_err(|e| { error!("Cannot parse ForwarderHostSetup: {e}"); Error::JNI(e) })?;
        let mut session = ForwarderSessions {
            listening_ports: BTreeMap::new(),
            tcp4_forwarders: HashMap::new(),
            reverse_connected_services: BTreeMap::new(),
            cid: cid as u32,
            jni_h: Arc::new(Mutex::new(JNIHandler {
                vm: jni_env.get_java_vm().map_err(Error::JNI)?,
                cb: jni_env.new_global_ref(jni_cb).map_err(Error::JNI)?,
            })),
            rt: Arc::new(
                tokio::runtime::Builder::new_multi_thread()
                    .enable_all()
                    .build()
                    .expect("Failed to create tokio runtime")
            ),
        };
        debug!("ForwarderSessions: received ForwarderHostSetup from Kotlin = {setup:?}");
        Ok(session)
    }

    fn include_reverse_connected_service(&mut self, service: Box<dyn ReverseConnectedService>) {
        self.reverse_connected_services.insert(service.get_vsock_port(), Mutex::new(service));
    }

    /// Adds or removes listeners based on the latest listening ports from the D-Bus thread.
    fn process_update_queue(&mut self, poll_ctx: &PollContext<Token>) -> Result<()> {
        // Unwrap of LockResult is customary.
        let mut update_queue = UPDATE_QUEUE.lock().unwrap();
        let mut active_ports: BTreeSet<u16> = BTreeSet::new();

        // Add any new listeners first.
        while let Some(port) = update_queue.pop_front() {
            // Ignore privileged ports.
            if port < 1024 {
                continue;
            }
            if let BTreeMapEntry::Vacant(o) = self.listening_ports.entry(port) {
                // Failing to bind a port is not fatal, but we should log it.
                // Both IPv4 and IPv6 localhost must be bound since the host may resolve
                // "localhost" to either.
                let tcp4_listener = match TcpListener::bind((Ipv4Addr::LOCALHOST, port)) {
                    Ok(listener) => listener,
                    Err(e) => {
                        warn!("failed to bind TCPv4 port: {e}");
                        continue;
                    }
                };
                let tcp6_listener = match TcpListener::bind((Ipv6Addr::LOCALHOST, port)) {
                    Ok(listener) => listener,
                    Err(e) => {
                        warn!("failed to bind TCPv6 port: {e}");
                        continue;
                    }
                };
                poll_ctx
                    .add(&tcp4_listener, Token::Ipv4Listener(port))
                    .map_err(Error::PollContextAdd)?;
                poll_ctx
                    .add(&tcp6_listener, Token::Ipv6Listener(port))
                    .map_err(Error::PollContextAdd)?;
                o.insert(PortListeners { tcp4_listener, tcp6_listener });
            }
            active_ports.insert(port);
        }

        // Iterate over the existing listeners; if the port is no longer in the
        // listener list, remove it.
        let old_ports: Vec<u16> = self.listening_ports.keys().cloned().collect();
        for port in old_ports.iter() {
            if !active_ports.contains(port) {
                // Remove the PortListeners struct first - on error we want to drop it and the
                // fds it contains.
                let _listening_port = self.listening_ports.remove(port);
            }
        }
        info!("forwarder_host ports: active {active_ports:?}, listening {0:?}", self.listening_ports.keys());

        // Consume the eventfd.
        UPDATE_EVT.read().map_err(Error::UpdateEventRead)?;

        Ok(())
    }

    /// Connects to vsock and hand over to reverse-connected services
    fn process_reverse_connect_queue(&mut self, poll_ctx: &PollContext<Token>) -> Result<()> {
        // Unwrap of LockResult is customary.
        let mut reverse_connect_queue = REVCONN_QUEUE.lock().unwrap();

        // Forward connections one by one
        while let Some(port) = reverse_connect_queue.pop_front() {
            let fd: RawFd;
            let connection = {
                let jni_h = self.jni_h.clone();
                let service = self.reverse_connected_services.get_mut(&port).ok_or(Error::NoRcServiceForPort(port))?
                    .get_mut().map_err(|_| Error::NoRcServiceForPort(port))?;
                fd = jni_h.lock().unwrap().hostConnectVsock(port)?;
                service.on_new_connection(fd)
            };
            match connection {
                Err(e) => {
                    error!("Reverse-connected service error on accepting new connection: {e}");
                    self.jni_h.lock().unwrap().hostDisconnectVsock(fd).ok();
                    return Err(e);
                },
                Ok(None) => {},
                Ok(Some(forwarder_session)) => { self.include_session(poll_ctx, forwarder_session, port)?; },
            }
        }

        // Consume the eventfd.
        REVCONN_EVT.read().map_err(Error::RcsEventRead)?;

        Ok(())
    }

    /// Disconnect all fd queued for disconnection
    fn process_disconnect_queue(&mut self) -> Result<()> {
        // Unwrap of LockResult is customary.
        let mut disconnect_queue = DISCONN_QUEUE.lock().unwrap();

        // Disconnect connections one by one
        while let Some(fd) = disconnect_queue.pop_front() {
            self.jni_h.lock().unwrap().hostDisconnectVsock(fd)?;
        }

        // Consume the eventfd.
        DISCONN_EVT.read().map_err(Error::RcsEventRead)?;

        Ok(())
    }

    fn accept_connection(
        &mut self,
        _poll_ctx: &PollContext<Token>,
        port: u16,
        sock_family: SocketFamily,
    ) -> Result<()> {
        info!("Incoming connection on port {port}");
        let port_listeners =
            self.listening_ports.get(&port).ok_or(Error::NoListenerForPort(port))?;

        let listener = match sock_family {
            SocketFamily::Ipv4 => &port_listeners.tcp4_listener,
            SocketFamily::Ipv6 => &port_listeners.tcp6_listener,
        };

        // Switching to tokio session due to stability issues.
        let jni_h = self.jni_h.clone();
        spawn_forwarder_session(listener, self.cid, jni_h, self.rt.clone())?;
        Ok(())
    }

    fn include_session(&mut self, poll_ctx: &PollContext<Token>, session: ForwarderSession, port: i32) -> Result<()> {
        let tag = session.local_stream().as_raw_fd() as u32;

        poll_ctx
            .add(session.local_stream(), Token::LocalSocket(tag))
            .map_err(Error::PollContextAdd)?;
        poll_ctx
            .add(session.remote_stream(), Token::RemoteSocket(tag))
            .map_err(Error::PollContextAdd)?;

        self.tcp4_forwarders.insert(tag, session);

        info!("Event-based forwarder created and running for incoming connection on port {port}");
        Ok(())
    }

    fn forward_from_local(&mut self, poll_ctx: &PollContext<Token>, tag: SessionTag) -> Result<()> {
        let session = self.tcp4_forwarders.get_mut(&tag).ok_or(Error::NoSessionForTag(tag))?;
        let shutdown = session.forward_from_local(true).unwrap_or(true);
        if shutdown {
            poll_ctx.delete(session.local_stream()).map_err(Error::PollContextDelete)?;
            if session.is_shut_down() {
                let vsock_rawfd = session.remote_stream().as_raw_fd();
                self.jni_h.lock().unwrap().hostDisconnectVsock(vsock_rawfd).ok();
                self.tcp4_forwarders.remove(&tag);
            }
        }

        Ok(())
    }

    fn forward_from_remote(
        &mut self,
        poll_ctx: &PollContext<Token>,
        tag: SessionTag,
    ) -> Result<()> {
        let session = self.tcp4_forwarders.get_mut(&tag).ok_or(Error::NoSessionForTag(tag))?;
        let shutdown = session.forward_from_remote(true).unwrap_or(true);
        if shutdown {
            poll_ctx.delete(session.remote_stream()).map_err(Error::PollContextDelete)?;
            if session.is_shut_down() {
                let vsock_rawfd = session.remote_stream().as_raw_fd();
                self.jni_h.lock().unwrap().hostDisconnectVsock(vsock_rawfd).ok();
                self.tcp4_forwarders.remove(&tag);
            }
        }

        Ok(())
    }

    // FIXME: as of Android 17 (no QPR), upstream implemented this in a way that, if the VM is very slow in either
    //     accepting connections or reading what this writes, then this function would be blocked
    //     on processing just one event, and the rest gets queued up until it unblocks.
    //     An easy proof-of-concept is, on vanilla Terminal app,
    //         dd if=/dev/random of=~/server/random bs=1024 count=102400 # prepare a 100MB random file for download
    //         python3 -m http.server 8080
    //     And allow port forwarding for port 8080. Open browser and load localhost:8080, and a directory listing
    //     of ~/server in the VM will show, and you can download the random file at this point.
    //     Then on Termux, install python, and in python, run
    //         import time
    //         import socket
    //         s = socket.socket()
    //         s.connect(("127.0.0.1", 8080)) # connect to the VM's python http server via port-forwarding
    //         s.send(b"GET /random HTTP/1.1\r\nHost: localhost:8080\r\nUser-Agent: curl/8.18.0\r\nAccept: */*\r\n\r\n")
    //         print(s.recv(1024)) # Download only 1KB of the 100MB random file and let the stream hang
    //         time.sleep(3600) # Let it sit for an hour
    //     When python is sleeping, you will find that the browser is no longer able to reload localhost:8080 or
    //     download the random file.
    //     Quit/kill python and the browser will be able to load again.
    // 
    //     Anyway, good luck running anything multithreaded with it. I'm gonna refactor it with tokio.
    fn run(mut self) -> Result<()> {
        let poll_ctx: PollContext<Token> = PollContext::new().map_err(Error::PollContextNew)?;
        poll_ctx.add(&*UPDATE_EVT, Token::UpdatePorts).map_err(Error::PollContextAdd)?;
        poll_ctx.add(&*REVCONN_EVT, Token::ReverseConnect).map_err(Error::PollContextAdd)?;
        poll_ctx.add(&*DISCONN_EVT, Token::VsockDisconnect).map_err(Error::PollContextAdd)?;
        poll_ctx.add(&*SHUTDOWN_EVT, Token::Shutdown).map_err(Error::PollContextAdd)?;

        loop {
            let events = poll_ctx.wait().map_err(Error::PollWait)?;

            for event in events.iter_readable() {
                match event.token() {
                    Token::Shutdown => {
                        self.reverse_connected_services.clear();
                        match Arc::into_inner(self.rt) {
                            Some(rt) => { rt.shutdown_timeout(std::time::Duration::from_millis(500)); },
                            None => { error!("ForwarderSession shutdown dirty: tokio runtime still possessed elsewhere"); },
                        }
                        let mut jni_h = self.jni_h.lock().unwrap();
                        jni_h.hostDisconnectVsock(-1) // disconnect all
                            .inspect_err(|e| error!("ForwarderSession shutdown dirty, closing vsock error: {e}")).ok();
                        return Ok(());
                    }
                    Token::UpdatePorts => {
                        if let Err(e) = self.process_update_queue(&poll_ctx) {
                            error!("error updating listening ports: {e}");
                        }
                    }
                    Token::ReverseConnect => {
                        if let Err(e) = self.process_reverse_connect_queue(&poll_ctx) {
                            error!("error processing reverse-connecting vsock queue: {e}");
                        }
                    }
                    Token::VsockDisconnect => {
                        if let Err(e) = self.process_disconnect_queue() {
                            error!("error processing disconnecting vsock ports: {e}");
                        }
                    }
                    Token::Ipv4Listener(port) => {
                        if let Err(e) = self.accept_connection(&poll_ctx, port, SocketFamily::Ipv4)
                        {
                            error!("error accepting connection: {e}");
                        }
                    }
                    Token::Ipv6Listener(port) => {
                        if let Err(e) = self.accept_connection(&poll_ctx, port, SocketFamily::Ipv6)
                        {
                            error!("error accepting connection: {e}");
                        }
                    }
                    Token::LocalSocket(tag) => {
                        if let Err(e) = self.forward_from_local(&poll_ctx, tag) {
                            error!("error forwarding local traffic: {e}");
                        }
                    }
                    Token::RemoteSocket(tag) => {
                        if let Err(e) = self.forward_from_remote(&poll_ctx, tag) {
                            error!("error forwarding remote traffic: {e}");
                        }
                    }
                }
            }
        }
    }
}

/// Creates a forwarder session from a `listener` that has a pending connection to accept.
fn spawn_forwarder_session(
    listener: &TcpListener,
    _cid: u32,
    jni_h: Arc<Mutex<JNIHandler>>,
    rt: Arc<Runtime>,
) -> Result<()> {
    let (tcp_stream, _) = listener.accept().map_err(Error::TcpAccept)?;
    tcp_stream.set_nonblocking(true).map_err(Error::TcpAccept)?;
    // Cannot bind vsock ports due to permission issues. Use callback to obtain connection instead.
    // Note that the original implementation is host=initiate + guest=connect,
    // while using connectVsock() can only give you host=connect + guest=initiate.
    // Therefore, a different guest/linux_vm_manager implementation is needed to switch from
    //   socat VSOCK-CONNECT...
    // to
    //   socat VSOCK-LISTEN...

    let tcp4_port = listener.local_addr().map_err(Error::TcpListenerPort)?.port();
    let vsock_port = tcp4_port;

    // Ask guest to connect.
    info!("forwarder_host setting up guest connection: VSOCK-LISTEN ({vsock_port}) > TCP-CONNECT ({tcp4_port})");

    // Note: now guaranteed to have accepted the vsock connection on return
    jni_h.lock().unwrap().onForwardingRequestReceived(tcp4_port as i32, vsock_port as i32)?;
    // Check if shutdown is requested
    let poll_ctx: PollContext<Token> = PollContext::new().map_err(Error::PollContextNew)?;
    poll_ctx.add(&*SHUTDOWN_EVT, Token::Shutdown).map_err(Error::PollContextAdd)?;
    let events = poll_ctx.wait_timeout(std::time::Duration::from_secs(0)).map_err(Error::PollWait)?;
    if let Some(event) = events.iter_readable().next() {
        if let Token::Shutdown = event.token() { Err(Error::ShutdownRequested)? }
    }
    // Connect from host and assume that the guest is listening on the vsock.
    info!("forwarder_host setting up connection: TCP-LISTEN ({tcp4_port}) > VSOCK-CONNECT ({vsock_port})");
    let vsock_rawfd = jni_h.lock().unwrap().hostConnectVsock(vsock_port.into())?;

    rt.clone().spawn(async move {
        // The original workflow of listening for vsock connection does not apply.
        // Simply try connecting the vsock.
        // Safety: fd only used in rust, and closing in jni is called when done, and specified not handling closing
        let mut vsock_stream = unsafe { AsyncBorrowedFdStream::new(&vsock_rawfd, rt, true) };
        let mut tcp_stream = tokio::net::TcpStream::from_std(tcp_stream).map_err(Error::TcpAccept)?;
        match tokio::io::copy_bidirectional(&mut vsock_stream, &mut tcp_stream).await {
            Ok(res) => debug!("transfer closed ({}, {})", res.0, res.1),
            Err(err) => error!("transfer error: {:?}", err),
        }
        let mut disc_queue = DISCONN_QUEUE.lock().unwrap();
        disc_queue.push_back(vsock_rawfd);
        DISCONN_EVT.write(1).expect("failed to write disconnect eventfd");
        Ok::<(), Error>(())
    });
    Ok(())
}

#[allow(non_snake_case)]
#[derive(Debug)]
struct ForwarderHostSetup {
    rcServices: Vec<i32>,
}

impl ForwarderHostSetup {
    fn get_field<'a, 'b>(jni_env: &mut JNIEnv<'a>, obj: &JObject<'b>, field: &str, ty: &str) -> result::Result<JValueOwned<'a>, jni::errors::Error> {
        jni_env.get_field(obj, field, ty).inspect_err(|e| error!("failed to get field {field}: {e}"))
    }

    fn get_field_int_array(jni_env: &mut JNIEnv, obj: &JObject, field: &str) -> result::Result<Vec<i32>, jni::errors::Error> {
        let array = Self::get_field(jni_env, obj, field, "[I")?
            .l().inspect_err(|e| error!("failed to cast JValueOwned -> JObject: {e}"))?;
        let int_array = JIntArray::from(array);
        let len = jni_env
            .get_array_length(&int_array)
            .inspect_err(|e| error!("failed to get array length: {e}"))?;
        let mut values = vec![0i32; len as usize];
        jni_env
            .get_int_array_region(&int_array, 0, &mut values)
            .inspect_err(|e| error!("failed to copy IntArray contents: {e}"))?;
        Ok(values)
    }

    fn get_field_int(jni_env: &mut JNIEnv, obj: &JObject, field: &str) -> result::Result<i32, jni::errors::Error> {
        Self::get_field(jni_env, obj, field, "I")?.i().inspect_err(|e| error!("failed to cast field {field} as int: {e}"))
    }

    fn get_field_bool(jni_env: &mut JNIEnv, obj: &JObject, field: &str) -> result::Result<bool, jni::errors::Error> {
        Self::get_field(jni_env, obj, field, "Z")?.z().inspect_err(|e| error!("failed to cast field {field} as int: {e}"))
    }

    fn from_java(jni_env: &mut JNIEnv, setup: JObject) -> result::Result<ForwarderHostSetup, jni::errors::Error> {
        Ok(ForwarderHostSetup {
            rcServices: Self::get_field_int_array(jni_env, &setup, "rcServices")?,
        })
    }
}

fn run_forwarder_host(cid: i32, jni_env: JNIEnv, setup: JObject, jni_cb: JObject) -> Result<()> {
    debug!("Starting forwarder_host");
    let sessions = ForwarderSessions::new(cid, jni_env, setup, jni_cb)?;
    sessions.run()
}

/// JNI function for running forwarder_host.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_android_virtualization_koiterminal_ForwarderHost_run(
    env: JNIEnv,
    _clazz: JClass,
    cid: jint,
    setup: JObject,
    callback: JObject,
) {
    android_logger::init_once(
        Config::default().with_max_level(LevelFilter::Debug).with_tag("ForwarderHost")
            .with_filter(FilterBuilder::new().parse("debug,tokio=info").build()),
    );

    // Clear shutdown event FD before running forwarder host.
    SHUTDOWN_EVT.write(1).expect("Failed to write shutdown event FD");
    SHUTDOWN_EVT.read().expect("Failed to consume shutdown event FD");

    match run_forwarder_host(cid, env, setup, callback) {
        Ok(_) => {
            info!("forwarder_host is terminated");
        }
        Err(e) => {
            error!("Error on forwarder_host: {e:?}");
        }
    }
}

/// JNI function for terminating forwarder_host.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_android_virtualization_koiterminal_ForwarderHost_shutdown(
    _env: JNIEnv,
    _clazz: JClass,
) {
    SHUTDOWN_EVT.write(1).expect("Failed to write shutdown event FD");
}

/// JNI function for updating listening ports.
#[unsafe(no_mangle)]
pub extern "C" fn Java_com_android_virtualization_koiterminal_ForwarderHost_updateListeningPorts(
    env: JNIEnv,
    _clazz: JClass,
    ports: JIntArray,
) {
    let length = env.get_array_length(&ports).expect("Failed to get length of port array");
    let mut buf = vec![0; length as usize];
    env.get_int_array_region(ports, 0, &mut buf).expect("Failed to get port array");

    let mut update_queue = UPDATE_QUEUE.lock().unwrap();
    update_queue.clear();
    for port in buf {
        update_queue.push_back(port.try_into().expect("Failed to add port into update queue"));
    }
    UPDATE_EVT.write(1).expect("failed to write update eventfd");
}

/// JNI function for request connection from reverse-connected services.
/// fun requestReverseConnection(vsockPort: Int)
#[no_mangle]
pub extern "C" fn Java_com_android_virtualization_koiterminal_ForwarderHost_requestReverseConnection(
    _env: JNIEnv,
    _clazz: JClass,
    vsock_port: jint,
) {
    let mut revconn_queue = REVCONN_QUEUE.lock().unwrap();
    revconn_queue.push_back(vsock_port);
    REVCONN_EVT.write(1).expect("failed to write reverse-connect eventfd");
}

