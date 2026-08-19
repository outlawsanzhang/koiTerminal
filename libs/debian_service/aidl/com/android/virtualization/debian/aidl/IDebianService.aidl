/*
 * Copyright 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.virtualization.debian.aidl;

import com.android.virtualization.debian.aidl.IFileSystemObserverCallback;
import com.android.virtualization.debian.aidl.ISftpServerCallback;
import com.android.virtualization.debian.aidl.IVmActivePortListener;
import com.android.virtualization.debian.aidl.IVmLogCallback;
import com.android.virtualization.debian.aidl.IVmUrlCallback;
import com.android.virtualization.debian.aidl.RecentFileInfo;
import com.android.virtualization.debian.aidl.SearchFileInfo;

// Controls debian guest agents from Terminal App
interface IDebianService {
    const long VSOCK_PORT = 4000;

    oneway void setVmActivePortListener(IVmActivePortListener listener);
    @SuppressWarnings(value={"mixed-oneway"}) void requestForwarding(int guestTcpPort, int vsockPort);
    oneway void requestStorageBalloon(long availableBytes);

    /**
     * Updates the clipboard in the guest.
     */
    oneway void updateClipboard(String text);

    /**
     * Reads the current clipboard content from the guest.
     */
    String readClipboard();

    /** Passes a callback to the guest, for when the guest wants to open a url in the host. */
    oneway void setVmUrlCallback(in @nullable IVmUrlCallback callback);

    /**
     * Starts streaming logs from the guest using a callback.
     * @param source The source of the logs (e.g. "syslog", "journald", etc.)
     * @param callback The callback to receive log lines.
     */
    oneway void startStreamingLogs(String source, IVmLogCallback callback);

    /**
     * Starts the SFTP server in the guest.
     *
     * @param sftpToken A unique one-time secret token to authenticate the client.
     * @param callback The callback to report the result.
     */
    oneway void startSftpServer(String sftpToken, in ISftpServerCallback callback);

    /**
     * Sets a callback to receive file system mutation events from watched guest directories.
     */
    oneway void setFileSystemObserver(in @nullable IFileSystemObserverCallback observer);

    /**
     * Recursively searches for files and directories within a guest directory matching a query.
     *
     * @param rootPath The root guest directory path to search under (must reside under
     *         /home/droid).
     * @param query The search query term to match against file or directory names.
     * @param limit The maximum number of search results to return.
     * @return List of matched SearchFileInfo entries.
     */
    List<SearchFileInfo> querySearchFiles(String rootPath, String query, int limit);

    /**
     * Queries recently modified files in the guest.
     *
     * @param rootPath The root directory to search under (e.g. "/home/droid").
     * @param limit The maximum number of files to return.
     * @return A list of files that were recently modified.
     */
    List<RecentFileInfo> queryRecentFiles(String rootPath, int limit);
}
