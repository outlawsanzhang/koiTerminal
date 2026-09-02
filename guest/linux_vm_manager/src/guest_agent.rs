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
use crate::aidl;
use {
    aidl::android::system::virtualizationcommon::IGuestAgent::{BnGuestAgent, IGuestAgent},
    aidl::com::android::virtualization::debian::aidl::IDebianService::{BpDebianService, IDebianService},
    aidl::com::android::virtualization::debian::aidl::IkoiService::{BpIkoiService, IkoiService},
};
use log::{info, error};

pub struct GuestAgent {
    debian_service: SIBinder,
    koi_service: SIBinder,
}

impl Interface for GuestAgent {}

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
    pub fn new_binder(debian_service: SIBinder, koi_service: SIBinder) -> rsbinder::SIBinder {
        info!("Creating GuestAgent");
        let guest_agent = GuestAgent { debian_service, koi_service };
        info!("Creating binder for GuestAgent");
        BnGuestAgent::new_binder(guest_agent).as_binder()
    }
}

impl IGuestAgent for GuestAgent {
    fn shutdownAsync(&self) -> BinderResult<()> {
        shutdown_async()
    }

    fn getAgentExtension(&self, name: &str) -> BinderResult<Option<SIBinder>> {
        if name == <BpDebianService as IDebianService>::descriptor() {
            Ok(Some(self.debian_service.clone()))
        } else if name == <BpIkoiService as IkoiService>::descriptor() {
            Ok(Some(self.koi_service.clone()))
        } else {
            Ok(None)
        }
    }
}
