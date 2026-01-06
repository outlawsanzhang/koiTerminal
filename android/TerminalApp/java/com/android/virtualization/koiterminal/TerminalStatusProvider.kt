/*
 * Copyright (C) 2026 The Android Open Source Project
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

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.android.virtualization.koiterminal.new2.core.Installer
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.core.VmState
import com.android.virtualization.terminal.LinuxVmManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * ContentProvider that exposes Linux VM status to system/privileged clients.
 *
 * Protected by ....koiterminal.MANAGE_TERMINAL permission. Which nobody has for now.
 */
class TerminalStatusProvider : ContentProvider() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        val statusUri = KoiVmManager.getInstance(ctx).statusUri
        scope.launch {
            VmController.vmState.collectLatest {
                ctx.contentResolver.notifyChange(statusUri, null)
            }
        }
        scope.launch {
            Installer.installState.collectLatest {
                ctx.contentResolver.notifyChange(statusUri, null)
            }
        }
        scope.launch {
            ProcessLifecycleOwner.get()
                .lifecycle
                .addObserver(
                    object : DefaultLifecycleObserver {
                        override fun onStart(owner: LifecycleOwner) {
                            ctx.contentResolver.notifyChange(statusUri, null)
                        }

                        override fun onStop(owner: LifecycleOwner) {
                            ctx.contentResolver.notifyChange(statusUri, null)
                        }
                    }
                )
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        return when (method) {
            LinuxVmManager.METHOD_GET_VM_STATUS -> {
                val image = InstalledImage.getDefault(ctx)
                val isInstalled = image.isInstalled()
                val isRunning = VmController.vmState.value is VmState.Running
                val isInstalling = Installer.isInstalling
                val isForeground =
                    ProcessLifecycleOwner.get()
                        .lifecycle
                        .currentState
                        .isAtLeast(Lifecycle.State.STARTED)

                Bundle().apply {
                    putBoolean(LinuxVmManager.KEY_IS_INSTALLED, isInstalled)
                    putBoolean(LinuxVmManager.KEY_IS_RUNNING, isRunning)
                    putBoolean(LinuxVmManager.KEY_IS_INSTALLING, isInstalling)
                    putBoolean(LinuxVmManager.KEY_IS_FOREGROUND, isForeground)
                }
            }
            LinuxVmManager.METHOD_IS_AUTO_PORT_FORWARD_ENABLED -> {
                val prefs =
                    ctx.getSharedPreferences(
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .PREFS_NAME,
                        android.content.Context.MODE_PRIVATE,
                    )
                val enabled =
                    prefs.getBoolean(
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .KEY_AUTO_FORWARD_ALL_PORTS,
                        false,
                    )
                Bundle().apply {
                    putBoolean(LinuxVmManager.KEY_IS_AUTO_PORT_FORWARD_ENABLED, enabled)
                }
            }
            LinuxVmManager.METHOD_SET_AUTO_PORT_FORWARD_ENABLED -> {
                val enabled =
                    extras?.getBoolean(LinuxVmManager.KEY_IS_AUTO_PORT_FORWARD_ENABLED, false)
                        ?: false
                val prefs =
                    ctx.getSharedPreferences(
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .PREFS_NAME,
                        android.content.Context.MODE_PRIVATE,
                    )
                prefs
                    .edit()
                    .putBoolean(
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .KEY_AUTO_FORWARD_ALL_PORTS,
                        enabled,
                    )
                    .apply()
                Bundle().apply { putBoolean(LinuxVmManager.KEY_RESULT, true) }
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
