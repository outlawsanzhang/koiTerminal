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

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.virtualization.terminal.GuestPathSanitizer
import com.android.virtualization.terminal.LinuxVmManager
import com.android.virtualization.terminal.LinuxVmStatus
import com.android.virtualization.terminal.LinuxVmStatusListener
import com.android.virtualization.terminal.StringUtils

internal class KoiVmManager(private val context: Context) : LinuxVmManager {

    // Should reroute these values to koi-managed versions:
    // - PROVIDER_AUTHORITY
    // - STATUS_URI
    // - PACKAGE_NAME

    val providerAuthority: String
        get() = context.packageName + KoiVmManager.KOI_PROVIDER_AUTHORITY

    val statusUri: Uri
        get() = Uri.parse("content://$providerAuthority/${LinuxVmManager.PATH_VM_STATUS}")

    val packageName: String
        get() = context.packageName

    // All below are copied from LinuxVmManagerImpl

    override fun runCommand(
        activity: Activity,
        command: String,
        background: Boolean,
        requestCode: Int,
    ) {
        val intent = createCommandIntent(command, background)
        activity.startActivityForResult(intent, requestCode)
    }

    override fun runCommand(
        activity: Activity,
        command: List<String>,
        background: Boolean,
        requestCode: Int,
    ) {
        val escapedCommand = command.joinToString(" ") { escapeShellArg(it) }
        runCommand(activity, escapedCommand, background, requestCode)
    }

    override fun shareDirectory(activity: Activity, uri: Uri, requestCode: Int) {
        val intent = createShareDirectoryIntent(uri)
        activity.startActivityForResult(intent, requestCode)
    }

    override fun runCommand(
        activity: Activity,
        sourceUri: Uri,
        relativeDestinationPath: String,
        command: List<String>,
        background: Boolean,
        requestCode: Int,
    ) {
        // Validate destination path up front so errors are thrown in the caller's process.
        GuestPathSanitizer.sanitize(relativeDestinationPath)

        val intent =
            createCommandIntent(
                command = command,
                background = background,
                relativeDestinationPath = relativeDestinationPath,
                sourceUri = sourceUri,
            )
        activity.startActivityForResult(intent, requestCode)
    }

    override fun getStatus(): LinuxVmStatus? {
        return try {
            val bundle =
                context.contentResolver.call(
                    providerAuthority,
                    LinuxVmManager.METHOD_GET_VM_STATUS,
                    null,
                    null,
                )
            if (bundle != null) {
                LinuxVmStatus(
                    isInstalled = bundle.getBoolean(LinuxVmManager.KEY_IS_INSTALLED, false),
                    isRunning = bundle.getBoolean(LinuxVmManager.KEY_IS_RUNNING, false),
                    isInstalling = bundle.getBoolean(LinuxVmManager.KEY_IS_INSTALLING, false),
                    isForeground = bundle.getBoolean(LinuxVmManager.KEY_IS_FOREGROUND, false),
                )
            } else {
                Log.w(KoiVmManager.TAG, "Failed to query Linux VM status: null bundle returned")
                null
            }
        } catch (e: Exception) {
            Log.w(KoiVmManager.TAG, "Failed to query Linux VM status", e)
            null
        }
    }

    override fun registerStatusListener(listener: LinuxVmStatusListener): AutoCloseable {
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    getStatus()?.let { listener.onStatusChanged(it) }
                }
            }

        context.contentResolver.registerContentObserver(statusUri, false, observer)

        // Deliver initial status immediately if available
        getStatus()?.let { listener.onStatusChanged(it) }

        return AutoCloseable { context.contentResolver.unregisterContentObserver(observer) }
    }

    override fun isAutoPortForwardEnabled(): Boolean {
        return try {
            val bundle =
                context.contentResolver.call(
                    providerAuthority,
                    LinuxVmManager.METHOD_IS_AUTO_PORT_FORWARD_ENABLED,
                    null,
                    null,
                )
            if (bundle == null) {
                Log.w(
                    KoiVmManager.TAG,
                    "Failed to check auto port forward status: null bundle returned",
                )
            }
            bundle?.getBoolean(LinuxVmManager.KEY_IS_AUTO_PORT_FORWARD_ENABLED, false) ?: false
        } catch (e: Exception) {
            Log.w(KoiVmManager.TAG, "Failed to check auto port forward status", e)
            false
        }
    }

    override fun setAutoPortForwardEnabled(enabled: Boolean): Boolean {
        return try {
            val extras =
                Bundle().apply {
                    putBoolean(LinuxVmManager.KEY_IS_AUTO_PORT_FORWARD_ENABLED, enabled)
                }
            val bundle =
                context.contentResolver.call(
                    providerAuthority,
                    LinuxVmManager.METHOD_SET_AUTO_PORT_FORWARD_ENABLED,
                    null,
                    extras,
                )
            if (bundle == null) {
                Log.w(
                    KoiVmManager.TAG,
                    "Failed to set auto port forward status: null bundle returned",
                )
            }
            bundle?.getBoolean(LinuxVmManager.KEY_RESULT, false) ?: false
        } catch (e: Exception) {
            Log.w(KoiVmManager.TAG, "Failed to set auto port forward status", e)
            false
        }
    }

    private fun createCommandIntent(
        command: String,
        background: Boolean = false,
        relativeDestinationPath: String? = null,
        sourceUri: Uri? = null,
    ): Intent {
        require(command.isNotBlank()) { "Command must not be blank." }
        require(!StringUtils.containsControlChars(command)) {
            "Command must not contain newlines or control characters."
        }

        val uri =
            Uri.Builder()
                .scheme(LinuxVmManager.SCHEME)
                .authority(LinuxVmManager.HOST_START)
                .appendQueryParameter(LinuxVmManager.PARAM_CMD, command)
                .apply {
                    relativeDestinationPath?.let {
                        appendQueryParameter(LinuxVmManager.PARAM_DEST_PATH, it)
                    }
                }
                .appendQueryParameter(LinuxVmManager.PARAM_BACKGROUND, background.toString())
                .build()

        return Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(packageName)
            sourceUri?.let {
                clipData = ClipData.newRawUri("sourceUri", it)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun createCommandIntent(
        command: List<String>,
        background: Boolean = false,
        relativeDestinationPath: String? = null,
        sourceUri: Uri? = null,
    ): Intent {
        require(command.isNotEmpty()) { "Command list must not be empty." }

        val escapedCommand = command.joinToString(" ") { escapeShellArg(it) }
        return createCommandIntent(escapedCommand, background, relativeDestinationPath, sourceUri)
    }

    private fun escapeShellArg(arg: String): String {
        return "'" + arg.replace("'", "'\\''") + "'"
    }

    private fun createShareDirectoryIntent(uri: Uri): Intent {
        require(uri.scheme == LinuxVmManager.SCHEME_CONTENT) {
            "URI scheme must be '${LinuxVmManager.SCHEME_CONTENT}', but was '${uri.scheme}'."
        }

        return Intent(LinuxVmManager.ACTION_SHARE_DIRECTORY, uri).apply {
            setPackage(packageName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
    }

    // All below are changed from LinuxVmManager

    companion object {
        internal const val TAG: String = "KoiVmManager"

        const val KOI_PROVIDER_AUTHORITY: String = ".provider"

        /**
         * Returns an instance of [KoiVmManager] tied to the provided [context].
         *
         * @param context Context used to interact with the Terminal app and ContentProvider.
         * @return [KoiVmManager] instance.
         */
        @JvmStatic
        fun getInstance(context: Context): KoiVmManager =
            KoiVmManager(context.applicationContext)
    }
}
