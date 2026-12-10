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

use rsbinder::*;
use crate::{aidl, aidl_qpr2};
use {
    aidl::android::system::virtualizationcommon::IGuestAgent::{BnGuestAgent, IGuestAgent},
    aidl_qpr2::android::system::virtualizationcommon::IGuestAgent::{BnGuestAgent as BnGuestAgentQPR2, IGuestAgent as IGuestAgentQPR2},
};
use log::{info, error};

pub struct GuestAgent {}

pub struct GuestAgentQPR2 {}

impl Interface for GuestAgent {}

impl Interface for GuestAgentQPR2 {}

fn shutdown_async() -> BinderResult<()> {
    if let Ok(true) = std::fs::exists("/tmp/linux_vm_manager/shutdown.pipe") {
        if let Ok(()) = std::fs::write("/tmp/linux_vm_manager/shutdown.pipe", "1\n") {
            return Ok(());
        }
    }
    shutdown_runner::power_off().map_err(|e| {
        error!("Error in power_off(), {e:?}");
        Status::new_service_specific_error(-1, None)
    })
}

impl GuestAgent {
    pub fn new_binder() -> Strong<dyn IGuestAgent> {
        info!("Creating GuestAgent");
        let guest_agent = GuestAgent {};
        info!("Creating binder for GuestAgent");
        // BnGuestAgent::new_binder_with_features(guest_agent, BinderFeatures::default())
        BnGuestAgent::new_binder(guest_agent)
    }
}

impl IGuestAgent for GuestAgent {
    fn shutdownAsync(&self) -> BinderResult<()> {
        shutdown_async()
    }
}

impl GuestAgentQPR2 {
    pub fn new_binder() -> Strong<dyn IGuestAgentQPR2> {
        info!("Creating GuestAgent");
        let guest_agent = GuestAgentQPR2 {};
        info!("Creating binder for GuestAgent");
        // BnGuestAgentQPR2::new_binder_with_features(guest_agent, BinderFeatures::default())
        BnGuestAgentQPR2::new_binder(guest_agent)
    }
}

impl IGuestAgentQPR2 for GuestAgentQPR2 {
    fn shutdownAsync(&self) -> BinderResult<()> {
        shutdown_async()
    }

    fn getAgentExtension(&self, _name: &str) -> BinderResult<Option<SIBinder>> {
        Ok(None)
    }
}
