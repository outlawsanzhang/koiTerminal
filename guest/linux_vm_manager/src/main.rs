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

use rsbinder::*;
#[allow(clippy::all)]
mod aidl {
    rsbinder::include_aidl!("aidl");
}
mod aidl_qpr2 {
    rsbinder::include_aidl!("aidl_qpr2");
}
use guest_agent::{GuestAgent, GuestAgentQPR2};
// use debian_aidl_interface::binder::Strong;
use aidl::android::system::virtualmachineservice::IVirtualMachineService::IVirtualMachineService;
use aidl_qpr2::android::system::virtualmachineservice::IVirtualMachineService::{IVirtualMachineService as IVirtualMachineServiceQPR2};
use crate::debian_service::DebianService;
use crate::debian_service::{KoiService, PROTOCOL_V2};
use anyhow::{Context, Result};
use rsbinder::rpc::{RpcServer, RpcSession, transport::VsockTransport};
use vsock::VMADDR_CID_HOST;
use std::{panic, thread, time};
use std::process::exit;
use std::sync::Arc;
use log::{error, warn, info};

const GUEST_AGENT_PORT: u32 = 5000;

fn binder_err<T: std::fmt::Debug>(message: &str) -> impl Fn(T) -> Status
{
    let message_str = message.to_string();
    let wrapper = move |e| Status::new_service_specific_error(-1, Some(format!("{message_str}: {e:?}")));
    wrapper
}

pub fn run_as_server(vsock_port: u32, binder: rsbinder::SIBinder) -> Arc<RpcServer> {
    // rsbinder now supports android/vsock.
    let vsock_cid = vsock::get_local_cid().expect("Could not determine local CID");
    info!("Setting up guest agent rpc server at vsock {vsock_cid}:{vsock_port}");
    let server = RpcServer::setup_vsock_server(vsock_cid, vsock_port) // no loopback allowed
        .inspect_err(|e| error!("Failed to start guest agent rpc server at {vsock_cid}:{vsock_port}: {e}")).unwrap();
    info!("Setting up android16+ sessions");
    server.set_android13plus(PROTOCOL_V2);
    info!("Negotiating max threads");
    server.set_max_threads(4);
    info!("Running in background");
    server.set_root(binder).expect("Failed to populate guest agent root");
    server.run_background(); // dedicated thread outside tokio
    server
}

pub struct DeathReporter {
    tag: String,
}

impl DeathReporter {
    pub fn new(tag: &str) -> DeathReporter {
        DeathReporter{ tag: tag.into() }
    }
}

impl DeathRecipient for DeathReporter {
    fn binder_died(&self, who: &WIBinder) {
        error!("'{0}': Binder {who:#?} died", self.tag)
    }
}

pub fn umask(umask: u32) {
	unsafe { libc::umask(umask as libc::mode_t); }
}

fn get_vms_rpc_binder(death_recipient: Arc<DeathReporter>) -> Result<(RpcSession, rsbinder::SIBinder)> {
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
    binder.link_to_death_arc(&death_recipient).map_err(|e| warn!("Could not link to death recipient: {e:?}")).ok();
    Ok((session, binder))
}

fn main() -> Result<()> {
    umask(0o077); // default to rwx------ file permission
    std::fs::create_dir("/tmp/linux_vm_manager").ok();
    env_logger::builder().filter_level(log::LevelFilter::Debug).init();
    info!("Starting linux_vm_manager");

    // Redirect panic messages to stderr with backtrace
    panic::set_hook(Box::new(|panic_info| {
        error!("Panic: {panic_info}");
        let backtrace = std::backtrace::Backtrace::force_capture();
        error!("Backtrace: {:#?}", backtrace);
        exit(1);
    }));

    info!("DebianService::new_rpc_server()");
    let debian_server = DebianService::new_rpc_server();
    info!("DebianService::new_rpc_server() completed");

    info!("KoiService::new_rpc_server()");
    let koi_server = KoiService::new_rpc_server();
    info!("KoiService::new_rpc_server() completed");

    let death_recipient = Arc::new(DeathReporter::new("IVirtualMachineService"));
    let session_binder = get_vms_rpc_binder(death_recipient.clone());
    info!("Creating guest_agent");
    let guest_agent = GuestAgent::new_binder();
    let guest_agent_qpr2 = GuestAgentQPR2::new_binder();
    info!("Created guest_agent");
    let mut guest_agent_server: Option<Arc<RpcServer>> = None;
    match session_binder {
        Ok((_session, binder)) => {
            info!("Registering guest agent");
            let service: Strong<dyn IVirtualMachineService> = <dyn IVirtualMachineService as FromIBinder>::try_from(binder.clone())
                .map_err(binder_err("Could not cast binder to interface IVirtualMachineService"))?;
            if let Err(e) = service.registerGuestAgent(&guest_agent) {
                error!("Failed to register GuestAgent: {e:?}");
                info!("Retrying with the new GuestAgent API in Android 17 QPR2");
                let service: Strong<dyn IVirtualMachineServiceQPR2> = <dyn IVirtualMachineServiceQPR2 as FromIBinder>::try_from(binder.clone())
                    .map_err(binder_err("Could not cast binder to interface IVirtualMachineService"))?;
                guest_agent_server = Some(run_as_server(GUEST_AGENT_PORT, guest_agent_qpr2.as_binder()));
                if let Err(e) = service.registerGuestAgent(GUEST_AGENT_PORT.try_into().unwrap()) {
                    error!("Failed to register GuestAgentQPR2: {e:?}");
                } else {
                    info!("linux_vm_manager with debian service started, and guest agent registered");
                }
            } else {
                info!("linux_vm_manager with debian service started, and guest agent registered");
            }
        },
        Err(e) => {
            error!("Failed to connect to VirtualizationService: {e:?}");
        }
    }

    info!("Sleeping for one millennium"); // lol
    thread::sleep(time::Duration::from_hours(24*365242));
    debian_server.join_workers();
    koi_server.join_workers();
    if let Some(server) = guest_agent_server {
        server.join_workers();
    }

    info!("linux_vm_manager is shutting down");

    Ok(())
}
