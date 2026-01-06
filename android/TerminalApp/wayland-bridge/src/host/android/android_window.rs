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
use dashmap::DashMap;
use std::sync::LazyLock;

use jni::objects::JValue;
use jni::{jni_sig, jni_str};

use crate::ffi::windows::Surface;
use crate::host::host_application::{HostToplevelItem, WlHostApplication};
use crate::messages::{HostSurfaceId, WlHostApplicationWindowCreate};
use crate::renderer::vulkan::surface::swapchain::RendererWindowSurfaceData;

use super::jvm_interface::call_within_jvm_env;

static ANDROID_WINDOWS: LazyLock<DashMap<u64, AndroidWindow>> = LazyLock::new(DashMap::new);

pub struct AndroidWindow {
    // Handle that the JVM side code use to know which window is which
    pub app_activity_id: u64,
    // android.view.Surface can be destroyed when activity instance is still present
    pub native_window: Option<Surface>,
}

#[derive(Debug)]
pub struct AndroidPerWindow {
    pub create_info: WlHostApplicationWindowCreate,
}

impl Drop for AndroidWindow {
    fn drop(&mut self) {
        log::info!("Dropping AndroidWindow: {}", self.app_activity_id);
    }
}

impl WlHostApplication {
    pub fn host_android_surface_id_from_activity_id(
        &self,
        activity_id: u64,
    ) -> Option<HostSurfaceId> {
        let surface_identifier = self.host_android_window_activity_map.get(&activity_id);

        surface_identifier.copied()
    }

    pub(crate) fn host_android_create_window(
        &mut self,
        info: WlHostApplicationWindowCreate,
    ) -> RendererWindowSurfaceData {
        let window_activity =
            create_wayland_activity(info.target_window_size[0], info.target_window_size[1]);

        // Add our window activity id to surface id map
        self.host_android_window_activity_map.insert(window_activity, info.surface_id);

        // Add our top level item for this particular toplevel
        self.host_add_per_toplevel(
            info.surface_id,
            HostToplevelItem::Android(AndroidPerWindow { create_info: info.clone() }),
        );

        // The swapchain link will need to be established later when we
        // get the SurfaceCreated message from Android.
        RendererWindowSurfaceData::Android(std::ptr::null_mut())
    }

    pub(crate) fn host_android_destroy_window(&mut self, id: HostSurfaceId) {
        let mut activity_to_close = None;
        if let Some(toplevel_item) = self.host_get_per_toplevel(id) {
            if let HostToplevelItem::Android(_per_window) = toplevel_item {
                // Find the activity id for this surface id
                for (activity_id, surface_id) in self.host_android_window_activity_map.iter() {
                    if *surface_id == id {
                        activity_to_close = Some(*activity_id);
                        break;
                    }
                }
                // Remove the item if present within the map
                self.host_android_window_activity_map.retain(|_key, element| *element != id);
            }
        }

        if let Some(activity_id) = activity_to_close {
            log::info!(
                "Wayland client destroyed surface {}, finishing Activity {}",
                id,
                activity_id
            );
            close_wayland_activity(activity_id);
        }
    }

    pub(crate) fn host_android_show_window(&mut self, _id: HostSurfaceId, _visible: bool) {
        // Stub implementation. Android currently handles visibility changes automatically.
    }
}

pub fn create_wayland_activity(width_in_pixels: i32, height_in_pixels: i32) -> u64 {
    let window_dims_jni = &[JValue::Int(width_in_pixels), JValue::Int(height_in_pixels)];
    let result = call_within_jvm_env::<_, _, jni::errors::Error>(|jnienv| {
        let call_result = jnienv.call_static_method(
            jni_str!("com/android/virtualization/koiterminal/Application"),
            jni_str!("createWaylandActivity"), // Method name
            jni_sig!("(II)J"),                 // JNI signature: (II) -> long
            window_dims_jni,                   // Window Dimension arguments
        );

        match call_result {
            Err(error) => Err(error),
            Ok(activity_id) => Ok(activity_id.j().unwrap() as u64),
        }
    });

    let app_activity_id: u64 = result.expect("Failed to call create_wayland_activity");

    let window = AndroidWindow { app_activity_id, native_window: None };
    ANDROID_WINDOWS.insert(app_activity_id, window);
    app_activity_id
}

pub fn close_wayland_activity(activity_id: u64) {
    let activity_id_jni = &[JValue::Long(activity_id as i64)];
    let result = call_within_jvm_env::<_, _, jni::errors::Error>(|jnienv| {
        let call_result = jnienv.call_static_method(
            jni_str!("com/android/virtualization/koiterminal/Application"),
            jni_str!("closeWaylandActivity"),
            jni_sig!("(J)V"),
            activity_id_jni,
        );

        match call_result {
            Err(error) => Err(error),
            Ok(_) => Ok(()),
        }
    });

    if let Err(e) = result {
        log::error!("Failed to call closeWaylandActivity: {:?}", e);
    }
}

pub fn native_window_attach(app_activity_id: u64, app_native_window: Surface) -> Option<()> {
    if let Some(mut android_window) = ANDROID_WINDOWS.get_mut(&app_activity_id) {
        android_window.native_window = Some(app_native_window);
        Some(())
    } else {
        // Activity id was not found, flag an error
        None
    }
}

pub fn native_window_detach(app_activity_id: u64) {
    if let Some(mut android_window) = ANDROID_WINDOWS.get_mut(&app_activity_id) {
        android_window.native_window = None;
    } else {
        // Activity id was not found, flag an error
    }
}
