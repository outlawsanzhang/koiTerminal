/*
 * Copyright 2026 The Android Open Source Project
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
package com.android.virtualization.koiterminal

import com.android.virtualization.debian.aidl.IFileSystemObserverCallback
import com.android.virtualization.debian.aidl.ISftpServerCallback
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo

internal interface DebianServiceBase {
    fun shutdownDebian(): Boolean

    fun setAvailableStorageBytes(availableBytes: Long): Boolean

    fun startStreamingLogs(source: String)

    fun startSftpServer(sftpToken: String, callback: ISftpServerCallback)

    fun setFileSystemObserver(observer: IFileSystemObserverCallback?)

    fun querySearchFiles(rootPath: String, query: String, limit: Int): List<SearchFileInfo>?

    fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo>?

    fun stop()
}
