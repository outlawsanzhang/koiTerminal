// Copyright 2025, The Android Open Source Project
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

//! Linux VM Manager

mod debian_service;
mod guest_agent;
mod inotify_watcher;
mod url_forwarder;

use rsbinder::*;
#[allow(clippy::all)]
mod aidl {
    rsbinder::include_aidl!("aidl");
}
use guest_agent::GuestAgent;
// use debian_aidl_interface::binder::Strong;
use aidl::android::system::virtualmachineservice::IVirtualMachineService::IVirtualMachineService;
use crate::debian_service::DebianService;
use crate::debian_service::{KoiService, PROTOCOL_V2};
use anyhow::{Context, Result};
use rsbinder::rpc::{RpcServer, RpcServerHandle, RpcSession, transport::VsockTransport};
use vsock::VMADDR_CID_HOST;
use std::{panic};
use std::process::exit;
use std::sync::Arc;
use log::{error, warn, info};

// TODO(jiyong): randomize this
const GUEST_AGENT_PORT: u32 = 5000;

fn binder_err<T: std::fmt::Debug>(message: &str) -> impl Fn(T) -> Status
{
    let message_str = message.to_string();
    let wrapper = move |e| Status::new_service_specific_error(-1, Some(format!("{message_str}: {e:?}")));
    wrapper
}

pub fn run_as_server(vsock_port: u32, binder: rsbinder::SIBinder) -> (Arc<RpcServer>, RpcServerHandle) {
    // rsbinder now supports android/vsock.
    let vsock_cid = vsock::get_local_cid().expect("Could not determine local CID");
    info!("Setting up guest agent rpc server at vsock {vsock_cid}:{vsock_port}");
    let server = RpcServer::setup_vsock_server(vsock_cid, vsock_port) // no loopback allowed
        .inspect_err(|e| error!("Failed to start guest agent rpc server at {vsock_cid}:{vsock_port}: {e}")).unwrap();
    info!("Setting up android16+ sessions");
    server.set_android13plus(PROTOCOL_V2);
    info!("Negotiating max threads");
    server.set_max_threads(4).expect("Failed to set guest agent max threads");
    info!("Running in background");
    server.set_root(binder).expect("Failed to populate guest agent root");
    (server.clone(), server.run_background().expect("Failed to run guest agent in the background")) // dedicated thread outside tokio
}

pub fn umask(umask: u32) {
	unsafe { libc::umask(umask as libc::mode_t); }
}

fn get_vms_rpc_binder() -> Result<(RpcSession, rsbinder::SIBinder)> {
    let vsock_cid = vsock::get_local_cid().context("Could not determine local CID")?;
    let vsock_port = vsock_cid;
    info!("Starting guest agent with cid={vsock_cid}");

    // rsbinder now supports android/vsock.
    let session = (|| {
        info!("Connecting to host...");
        let transport = VsockTransport::connect(VMADDR_CID_HOST, vsock_port)?;
        info!("Launching android16+ session...");
        RpcSession::connect_android13plus(Box::new(transport), PROTOCOL_V2)
    })().map_err(binder_err("Could not connect to IVirtualMachineService"))?;

    info!("Negotiating max threads");
    session.negotiate(1).map_err(|e| warn!("Could not negotiate max threads for IVirtualMachineService: {e:?}")).ok();
    info!("Obtaining binder for IVirtualMachineService");
    let binder = session
        .get_root().map_err(binder_err("Could not get binder for IVirtualMachineService"))?;
    info!("Obtained binder for IVirtualMachineService");
    Ok((session, binder))
}

fn main() -> Result<()> {
    umask(0o077); // default to rwx------ file permission
    env_logger::builder().filter_level(log::LevelFilter::Debug).init();
    info!("Starting linux_vm_manager");

    // Redirect panic messages to stderr with backtrace
    panic::set_hook(Box::new(|panic_info| {
        error!("Panic: {panic_info}");
        let backtrace = std::backtrace::Backtrace::force_capture();
        error!("Backtrace: {:#?}", backtrace);
        exit(1);
    }));

    info!("DebianService::new_binder()");
    let debian_binder = DebianService::new_binder();
    info!("DebianService::new_binder() completed");

    info!("KoiService::new_binder()");
    let koi_binder = KoiService::new_binder();
    info!("KoiService::new_binder() completed");

    info!("Creating guest_agent");
    let guest_agent = GuestAgent::new_binder(debian_binder, koi_binder);
    info!("Created guest_agent");
    let (server, _server_loop) = run_as_server(GUEST_AGENT_PORT, guest_agent);
    std::thread::spawn(move || {
        server.join_workers();
    });

    let session_binder = get_vms_rpc_binder();
    match session_binder {
        Ok((_session, binder)) => {
            info!("Registering guest agent");
            let service: rsbinder::Result<Strong<dyn IVirtualMachineService>> = <dyn IVirtualMachineService as FromIBinder>::try_from(binder.clone());
            match service {
                Ok(service) => {
                    if let Err(e) = service.registerGuestAgent(GUEST_AGENT_PORT as i32) {
                        error!("Failed to register GuestAgent: {e:?}");
                    } else {
                        info!("linux_vm_manager with debian service started, and guest agent registered");
                    }
                },
                Err(e) => { error!("Could not cast binder to interface IVirtualMachineService: {e:?}"); }
            }
        },
        Err(e) => {
            error!("Failed to connect to VirtualizationService: {e:?}");
        }
    }

    // Block forever to keep the process running.
    // The previous implementation blocked on debian_server.join().
    // Now we can use park() or loop.
    std::thread::park();

    info!("linux_vm_manager is shutting down");

    Ok(())
}
