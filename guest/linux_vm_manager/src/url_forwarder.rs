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

//! URL forwarder server implementation for linux_vm_manager.

use anyhow::{Context, Result};
use rsbinder::*;
use crate::aidl;
use {
    aidl::com::android::virtualization::debian::aidl::{
        IVmUrlCallback::IVmUrlCallback,
        IVmUrlResponseCallback::{BnVmUrlResponseCallback, IVmUrlResponseCallback},
    },
};
use log::{error, info};
use std::fs::{self, Permissions};
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::Mutex;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{UnixListener, UnixStream};
use tokio::sync::oneshot;
use tokio::time::timeout;

struct VmUrlResponseCallbackImpl {
    tx: Mutex<Option<oneshot::Sender<bool>>>,
}

impl Interface for VmUrlResponseCallbackImpl {}

impl IVmUrlResponseCallback for VmUrlResponseCallbackImpl {
    fn onUrlHandled(&self, opened: bool) -> BinderResult<()> {
        if let Ok(mut guard) = self.tx.lock() {
            if let Some(tx) = guard.take() {
                let _ = tx.send(opened);
            }
        }
        Ok(())
    }
}

/// Timeout for reading the URL payload from the client UDS.
pub const SOCKET_READ_TIMEOUT: Duration = Duration::from_secs(1);

/// Timeout for writing the response back to the client UDS.
pub const SOCKET_WRITE_TIMEOUT: Duration = Duration::from_secs(1);

/// Timeout for waiting on the host decision (including user prompt interaction).
pub const URL_FORWARD_TIMEOUT: Duration = Duration::from_secs(60);

/// UDS response sent when the URL is forwarded to the host.
pub const SOCKET_RESPONSE_OK: &[u8] = b"OK\n";

/// UDS response sent when URL forwarding is disabled or rejected.
pub const SOCKET_RESPONSE_DISABLED: &[u8] = b"DISABLED\n";

/// Path to the Unix Domain Socket for URL forwarding.
pub const SOCKET_PATH: &str = "/run/url_forwarder/url_forwarder.sock";

/// 8000 octets is recommended per RFC 9110, https://www.rfc-editor.org/rfc/rfc9110.html
pub const MAX_URL_LENGTH: usize = 8000;

/// Runs as a server, setting up a UDS for clients (like socat) to write URLs to.
pub async fn run_server(
    callback_rx: tokio::sync::watch::Receiver<Option<Strong<dyn IVmUrlCallback>>>,
) -> Result<()> {
    info!("Starting integrated url_forwarder server...");

    let socket_path = Path::new(SOCKET_PATH);
    if let Some(parent) = socket_path.parent() {
        if !parent.exists() {
            fs::create_dir_all(parent).context("Failed to create socket directory")?;
            fs::set_permissions(parent, Permissions::from_mode(0o755))
                .context("Failed to set directory permissions")?;
        }
    }

    if socket_path.exists() {
        fs::remove_file(socket_path).context("Failed to remove stale socket file")?;
    }

    let listener = UnixListener::bind(socket_path).context("Failed to bind UDS")?;

    // Set permissions to allow any guest user to write to the socket.
    fs::set_permissions(socket_path, Permissions::from_mode(0o666))
        .context("Failed to set socket permissions")?;

    info!("Listening for URLs on {}", SOCKET_PATH);

    loop {
        match listener.accept().await {
            Ok((mut stream, _addr)) => {
                let callback_opt = { callback_rx.borrow().clone() };
                tokio::spawn(async move {
                    if let Err(e) = handle_client_url(&mut stream, callback_opt).await {
                        error!("Error handling URL forwarding request: {:?}", e);
                    }
                });
            }
            Err(e) => {
                error!("Failed to accept connection on url_forwarder socket: {:?}", e);
            }
        }
    }
}

async fn handle_client_url(
    stream: &mut UnixStream,
    service_opt: Option<Strong<dyn IVmUrlCallback>>,
) -> Result<()> {
    let mut url = String::new();
    timeout(SOCKET_READ_TIMEOUT, async {
        stream.take((MAX_URL_LENGTH + 1) as u64).read_to_string(&mut url).await
    })
    .await
    .context("Timeout reading URL from socket")?
    .context("Failed to read URL from socket")?;

    if url.len() > MAX_URL_LENGTH {
        error!("Received URL exceeding limit of {} bytes, ignoring.", MAX_URL_LENGTH);
        let _ = timeout(SOCKET_WRITE_TIMEOUT, stream.write_all(SOCKET_RESPONSE_DISABLED)).await;
        return Ok(());
    }

    let url = url.trim();
    if url.is_empty() {
        info!("Ignoring empty URL forwarding request");
        let _ = timeout(SOCKET_WRITE_TIMEOUT, stream.write_all(SOCKET_RESPONSE_DISABLED)).await;
        return Ok(());
    }

    let opened = match service_opt {
        Some(service) => forward_url_to_host(service, url).await,
        None => {
            info!("URL forwarding is disabled");
            false
        }
    };

    let response = if opened { SOCKET_RESPONSE_OK } else { SOCKET_RESPONSE_DISABLED };

    timeout(SOCKET_WRITE_TIMEOUT, stream.write_all(response))
        .await
        .context("Timeout writing response to socket")?
        .context("Failed to write response to socket")?;

    Ok(())
}

async fn forward_url_to_host(service: Strong<dyn IVmUrlCallback>, url: &str) -> bool {
    info!("Forwarding URL to host");
    let (tx, rx) = oneshot::channel();
    let callback_impl = VmUrlResponseCallbackImpl { tx: Mutex::new(Some(tx)) };
    let callback_binder =
        BnVmUrlResponseCallback::new_binder(callback_impl);

    if let Err(e) = service.openUrl(url, &callback_binder) {
        error!("Failed to invoke openUrl on host: {:?}", e);
        return false;
    }

    match timeout(URL_FORWARD_TIMEOUT, rx).await {
        Ok(Ok(opened)) => opened,
        _ => false,
    }
}
