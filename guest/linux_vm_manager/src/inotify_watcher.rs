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

//! Recursive filesystem observer daemon for `debian_service`.
//!
//! Monitors `/home/droid` using Linux `inotify` and streams real-time directory mutation events
//! over vsock/Binder to the host Android app (`GuestDocumentsProvider`), enabling sub-second
//! UI updates in DocumentsUI.
//!
//! To prevent kernel `fs.inotify.max_user_watches` exhaustion and Binder IPC flooding during
//! guest I/O storms (such as compiler builds or repository checkouts), this module enforces:
//! 1. **Multi-Language Heuristic Skipping**: Ignores high-churn dependency and build trees.
//! 2. **Bounded Binder IPC Batches**: Aggregates modified directory paths to ensure we stay under
//!    per-Binder memory limits and don't continuously send paths for too long.
//! 3. **Storm Backlog Silent Drop**: If waiting events exceed limits, the daemon silently clears
//!    the queue without emitting Binder calls.

use rsbinder::*;
use crate::aidl;
use aidl::com::android::virtualization::debian::aidl::IFileSystemObserverCallback::IFileSystemObserverCallback;
use log::{error, info, warn};
use nix::poll::{poll, PollFd, PollFlags, PollTimeout};
use std::collections::{HashMap, HashSet};
use std::os::fd::AsFd;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

// Assume 100 bytes per path, keep it under a max 50KB of paths in one Binder call to conservatively
// keep us within 5% of the max 1MB Binder call.
const INOTIFY_MAX_PATHS_PER_BATCH: usize = 500;

// We want to send everything in under 2.5s to prevent ANRs (half of the 5s ANR limit)
//   = 500 paths/batch * 500ms batches = 2500 max paths in queue
const INOTIFY_MAX_QUEUE_BACKLOG: usize = 2500;

// When there are changes to send across, wait for a bit to accumulate changes to send over all at
// once.
const INOTIFY_BATCH_INTERVAL_MS: u64 = 500;

// When there is no activity, poll in intervals to check for new changes.
const INOTIFY_POLL_INTERVAL_MS: u64 = 250;

fn should_skip_dir(dir: &Path, name: &str) -> bool {
    // 1. Always skip version control databases and internal compiler/tooling caches
    if matches!(
        name,
        ".git"
            | ".repo"
            | ".svn"
            | ".hg"
            | ".jj"
            | "__pycache__"
            | ".cache"
            | ".pytest_cache"
            | ".mypy_cache"
            | ".gradle"
            | ".dart_tool"
            | ".next"
            | ".nuxt"
    ) || name.starts_with("bazel-")
        || name.ends_with(".egg-info")
    {
        return true;
    }

    // 2. Heuristic skip: only ignore build, dependency, and output trees if their project file
    //    exists in the parent
    let parent = match dir.parent() {
        Some(p) => p,
        None => return false,
    };

    match name {
        "target" => parent.join("Cargo.toml").exists() || parent.join("pom.xml").exists(),
        "node_modules" => parent.join("package.json").exists(),
        "venv" | ".venv" | "env" | ".env" => {
            dir.join("pyvenv.cfg").exists()
                || parent.join("pyproject.toml").exists()
                || parent.join("setup.py").exists()
                || parent.join("requirements.txt").exists()
        }
        "build" | "out" | "dist" => {
            parent.join("build.gradle").exists()
                || parent.join("build.gradle.kts").exists()
                || parent.join("Makefile").exists()
                || parent.join("CMakeLists.txt").exists()
                || parent.join("meson.build").exists()
                || parent.join("package.json").exists()
                || parent.join("Android.bp").exists()
                || parent.join("Android.mk").exists()
                || parent.join("pubspec.yaml").exists()
        }
        "vendor" => {
            parent.join("go.mod").exists()
                || parent.join("composer.json").exists()
                || parent.join("Gemfile").exists()
        }
        "deps" | "_build" => parent.join("mix.exs").exists(),
        _ => false,
    }
}

fn add_watches_recursive(
    inotify: &mut inotify::Inotify,
    watches: &mut HashMap<inotify::WatchDescriptor, PathBuf>,
    root: &Path,
    mask: inotify::WatchMask,
) {
    let mut stack = vec![root.to_path_buf()];

    while let Some(dir) = stack.pop() {
        if let Some(file_name) = dir.file_name().and_then(|n| n.to_str()) {
            if should_skip_dir(&dir, file_name) {
                continue;
            }
        }

        // Do not follow or watch symlinks to prevent traversal outside /home/droid
        if let Ok(metadata) = std::fs::symlink_metadata(&dir) {
            if metadata.file_type().is_symlink() {
                continue;
            }
        }

        match inotify.watches().add(&dir, mask) {
            Ok(wd) => {
                watches.insert(wd, dir.clone());
                if let Ok(entries) = std::fs::read_dir(&dir) {
                    for entry in entries.flatten() {
                        if let Ok(file_type) = entry.file_type() {
                            if file_type.is_dir() {
                                stack.push(entry.path());
                            }
                        }
                    }
                }
            }
            Err(e) => {
                warn!("Failed to add inotify watch: {e:?}");
            }
        }
    }
}

fn process_inotify_events(
    events: inotify::Events<'_>,
    inotify: &mut inotify::Inotify,
    watches: &mut HashMap<inotify::WatchDescriptor, PathBuf>,
    pending_parent_paths: &mut HashSet<String>,
    mask: inotify::WatchMask,
) {
    for event in events {
        if event.mask.contains(inotify::EventMask::IGNORED) {
            watches.remove(&event.wd);
            continue;
        }

        if let Some(dir_path) = watches.get(&event.wd) {
            pending_parent_paths.insert(dir_path.to_string_lossy().to_string());

            // Dynamically watch newly created or moved-in subdirectories
            if event.mask.contains(inotify::EventMask::ISDIR)
                && (event.mask.contains(inotify::EventMask::CREATE)
                    || event.mask.contains(inotify::EventMask::MOVED_TO))
            {
                if let Some(name) = event.name {
                    let new_sub_dir = dir_path.join(name);
                    add_watches_recursive(inotify, watches, &new_sub_dir, mask);
                }
            }
        }
    }
}

pub fn run_inotify_observer(
    watch_root: PathBuf,
    observer: Strong<dyn IFileSystemObserverCallback>,
    cancel_flag: Arc<AtomicBool>,
) -> Option<thread::JoinHandle<()>> {
    if !watch_root.exists() {
        warn!("Target watch path does not exist for inotify watching");
        return None;
    }

    // Note: In Android's vendored inotify crate (external/rust/android-crates-io/crates/inotify),
    // Inotify::init() internally calls inotify_init1(IN_CLOEXEC | IN_NONBLOCK). Therefore, the
    // underlying file descriptor is already in non-blocking mode by default.
    let mut inotify = match inotify::Inotify::init() {
        Ok(i) => i,
        Err(e) => {
            error!("Failed to initialize inotify: {e:?}");
            return None;
        }
    };

    // Note: WatchMask::MODIFY is intentionally omitted to prevent event flooding on every
    // write() syscall chunk. CLOSE_WRITE handles file modification completions.
    let mask = inotify::WatchMask::CREATE
        | inotify::WatchMask::DELETE
        | inotify::WatchMask::MOVED_FROM
        | inotify::WatchMask::MOVED_TO
        | inotify::WatchMask::CLOSE_WRITE
        | inotify::WatchMask::ATTRIB
        | inotify::WatchMask::DELETE_SELF
        | inotify::WatchMask::MOVE_SELF
        | inotify::WatchMask::DONT_FOLLOW;

    info!("Started recursive inotify observer daemon for guest filesystem");

    match thread::Builder::new()
        .name("inotify-daemon".to_string())
        .spawn(move || {
            // Perform recursive filesystem traversal inside background thread to avoid blocking Binder IPC
            let mut watches = HashMap::new();
            add_watches_recursive(&mut inotify, &mut watches, &watch_root, mask);

            let mut buffer = [0u8; 4096];
            let mut pending_parent_paths = HashSet::new();

            loop {
                if cancel_flag.load(Ordering::SeqCst) {
                    info!("Inotify observer daemon received cancellation signal; terminating cleanly.");
                    break;
                }

                // Poll inotify FD via safe nix wrapper to sleep cleanly in kernel with 0% CPU when idle
                let mut fds = [PollFd::new(inotify.as_fd(), PollFlags::POLLIN)];
                let timeout = PollTimeout::try_from(INOTIFY_POLL_INTERVAL_MS as i64).unwrap_or(PollTimeout::NONE);
                match poll(&mut fds, timeout) {
                    Ok(_) => {}
                    Err(nix::errno::Errno::EINTR) => continue,
                    Err(e) => {
                        error!("Fatal poll error on inotify descriptor ({e:?}). Terminating observer daemon.");
                        break;
                    }
                }

                if cancel_flag.load(Ordering::SeqCst) {
                    info!("Inotify observer daemon received cancellation signal; terminating cleanly.");
                    break;
                }

                match inotify.read_events(&mut buffer) {
                    Ok(events) => {
                        process_inotify_events(
                            events,
                            &mut inotify,
                            &mut watches,
                            &mut pending_parent_paths,
                            mask,
                        );
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        if pending_parent_paths.is_empty() {
                            continue;
                        }
                    }
                    Err(e) => {
                        if e.kind() == std::io::ErrorKind::Interrupted {
                            continue;
                        }
                        error!("Fatal error reading inotify events ({e:?}). Terminating observer daemon.");
                        break;
                    }
                }

                // Sleep to batch any rapid follow-up events
                thread::sleep(Duration::from_millis(INOTIFY_BATCH_INTERVAL_MS));

                // Drain any additional events that accumulated during the batching window
                while let Ok(events) = inotify.read_events(&mut buffer) {
                    process_inotify_events(
                        events,
                        &mut inotify,
                        &mut watches,
                        &mut pending_parent_paths,
                        mask,
                    );
                }

                // Flush non-empty batch over Binder/vsock to DocumentsUI
                if !pending_parent_paths.is_empty() {
                    if pending_parent_paths.len() > INOTIFY_MAX_QUEUE_BACKLOG {
                        warn!("Inotify storm backlog detected ({} paths > {}). Dropping event queue and notifying root directory.", pending_parent_paths.len(), INOTIFY_MAX_QUEUE_BACKLOG);
                        pending_parent_paths.clear();
                        // Fallback: Notify root directory (/home/droid) so that the Recents view and Root folder cache
                        // in DocumentsUI are invalidated. Note: This does not automatically refresh currently open subdirectories,
                        // but guarantees fresh results when the user navigates back to the root folder in DocumentsUI.
                        pending_parent_paths.insert(watch_root.to_string_lossy().to_string());
                    }

                    // Take up to INOTIFY_MAX_PATHS_PER_BATCH items without discarding the rest
                    let parent_paths: Vec<String> = pending_parent_paths
                        .iter()
                        .take(INOTIFY_MAX_PATHS_PER_BATCH)
                        .cloned()
                        .collect();
                    for path in &parent_paths {
                        pending_parent_paths.remove(path);
                    }
                    info!("Flushing inotify event batch for {} directories", parent_paths.len());
                    if let Err(e) = observer.onFileSystemEvents(&parent_paths) {
                        error!("FileSystemObserver callback failed (host disconnected?): {e:?}. Terminating inotify daemon.");
                        break;
                    }
                }
            }
        })
    {
        Ok(handle) => Some(handle),
        Err(e) => {
            error!("Failed to spawn inotify-daemon thread: {e:?}");
            None
        }
    }
}
