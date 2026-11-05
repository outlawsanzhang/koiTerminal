/*
 * Copyright (C) 2025 The Android Open Source Project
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
package com.android.virtualization.koiterminal.new2.core

import android.annotation.RequiresNoPermission
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.virtualizationcommon.IGuestAgent
import android.system.virtualmachine.VirtualMachine
import android.util.Log
import com.android.virtualization.debian.aidl.IDebianService
import com.android.virtualization.debian.aidl.IFileSystemObserverCallback
import com.android.virtualization.debian.aidl.IkoiService
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import com.android.virtualization.koiterminal.ClipboardController
import com.android.virtualization.koiterminal.DebianService
import com.android.virtualization.koiterminal.DebianServiceBase
import com.android.virtualization.koiterminal.InstalledImage
import com.android.virtualization.koiterminal.PortsStateManager
import com.android.virtualization.koiterminal.SftpClient
import com.android.virtualization.koiterminal.StorageBalloonWorker
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

data class OpenPort(val port: Int, val name: String, val isForwarded: Boolean) {
    fun isSaved() = name.isEmpty() || port == -1
}

/**
 * Manages guest agent connections, port forwarding, and clipboard syncing.
 *
 * <p>Architectural note:
 * <ul>
 * <li>Enforces thread-safety by routing all state modifications and lifecycle transitions through a
 *   single backing thread. This removes the need for locks, mutexes, or volatile state variables.
 * <li>Any blocking IPC calls, network operations, or disk I/O are offloaded to [Dispatchers.IO] to
 *   keep the single-threaded control loop responsive.
 * </ul>
 */
class GuestAgentController(
    private val context: Context,
    private val image: InstalledImage,
    private val scope: CoroutineScope,
) {
    private val aidlGuestAgent = image.isAidlGuestAgent()
    private var vm: VirtualMachine? = null
    private val controllerJob = SupervisorJob(scope.coroutineContext[Job])
    private val controllerScope = CoroutineScope(scope.coroutineContext + controllerJob)

    internal val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GuestAgentController-thread")
    }
    private val controlDispatcher = controlExecutor.asCoroutineDispatcher()

    private var debianService: DebianServiceBase? = null
    private var ikoiService: IkoiService? = null
    private var clipboardController: ClipboardController? = null
    private val portsStateManager = PortsStateManager.getInstance(context)

    private val _sftpClient = MutableStateFlow<SftpClient?>(null)
    val sftpClient: StateFlow<SftpClient?> = _sftpClient.asStateFlow()

    private val _ports = MutableStateFlow<List<OpenPort>>(emptyList())
    val ports: StateFlow<List<OpenPort>> = _ports.asStateFlow()

    private val _fileSystemEvents =
        MutableSharedFlow<Set<String>>(
            extraBufferCapacity = INOTIFY_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val fileSystemEvents: SharedFlow<Set<String>> = _fileSystemEvents.asSharedFlow()

    private val portsListener =
        object : PortsStateManager.Listener {
            override fun onPortsStateUpdated(oldActivePorts: Set<Int>, newActivePorts: Set<Int>) {
                try {
                    controllerScope.launch(controlDispatcher) { updatePortsState() }
                } catch (e: RejectedExecutionException) {
                    Log.w(TAG, "Control dispatcher is shut down; ignoring port update", e)
                }
            }
        }

    suspend fun start(vm: VirtualMachine, guestAgent: IGuestAgent, service: IDebianService, ikoiService: IkoiService?) =
        withContext(controlDispatcher) {
            Log.d(TAG, "Starting guest agent controller with AIDL")

            if (!aidlGuestAgent) {
                Log.w(TAG, "Ignoring AIDL setup. soong generated CIDATA is required")
                return@withContext
            }
            this@GuestAgentController.vm = vm
            Log.d(TAG, "Starting guest agent controller with AIDL")
            if (debianService != null) {
                Log.w(TAG, "GuestAgentController is started again. It might have crashed.")
                stopOnControlThread()
            }
            val serviceInstance =
                DebianService(context, controllerScope, image, vm, guestAgent, ikoiService, service)
            debianService = serviceInstance
            this@GuestAgentController.ikoiService = ikoiService

            withContext(Dispatchers.IO) {
                serviceInstance.startStreamingLogs("journald")
                serviceInstance.startStreamingLogs("syslog")
                serviceInstance.startStreamingLogs("dmesg")
                if (ikoiService == null || ikoiService.supportsStorageBalloon()) {
                    StorageBalloonWorker.start(context, serviceInstance)
                }
                startSftpServer(serviceInstance, vm)
            }

            val fileObserver = FileSystemObserverCallback(_fileSystemEvents)
            try {
                service.setFileSystemObserver(fileObserver)
            } catch (e: RemoteException) {
                Log.e(TAG, "Failed to set file system observer", e)
            }

            // Check if we were stopped or restarted while suspending (defending against
            // post-suspension races)
            if (debianService !== serviceInstance) {
                Log.w(TAG, "GuestAgentController was stopped or restarted during initialization.")
                return@withContext
            }

            clipboardController = ClipboardController(context, service)
            portsStateManager.registerListener(portsListener)
            updatePortsState()
        }

    fun stop() {
        if (controlExecutor.isShutdown) {
            return
        }
        try {
            if (Thread.currentThread().name == "GuestAgentController-thread") {
                stopOnControlThread()
            } else {
                // Android lifecycle callbacks (like onDestroy) are synchronous and expect
                // all resource cleanup to be completed before they return. We use runBlocking
                // to block the calling lifecycle thread, forcing the single-threaded control
                // dispatcher to finish stopOnControlThread() synchronously before we proceed
                // to shut down the executor.
                runBlocking(controlDispatcher) { stopOnControlThread() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error during stop", e)
        } finally {
            controlExecutor.shutdown()
        }
    }

    private fun stopOnControlThread() {
        controllerJob
            .cancelChildren() // Automatically cancels all child coroutines, keeping the job active
        clearTransientAppPorts()
        portsStateManager.unregisterListener(portsListener)
        clipboardController?.onDestroy()
        clipboardController = null
        val client = _sftpClient.value
        _sftpClient.value = null
        client?.close()
        val service = debianService
        debianService = null
        service?.let { it.stop() }
    }

    fun clearTransientAppPorts() {
        portsStateManager.clearTransientAppPorts()
    }

    suspend fun pullClipboardFromGuest() =
        withContext(controlDispatcher) {
            clipboardController?.let { withContext(Dispatchers.IO) { it.pullFromGuest() } }
        }

    suspend fun pushClipboardToGuest() =
        withContext(controlDispatcher) {
            clipboardController?.let { withContext(Dispatchers.IO) { it.pushToGuestIfNeeded() } }
        }

    suspend fun shutdownVm() =
        withContext(controlDispatcher) {
            debianService?.let { withContext(Dispatchers.IO) { it.shutdownDebian() } }
        }

    suspend fun querySearchFiles(
        rootPath: String,
        query: String,
        limit: Int,
    ): List<SearchFileInfo>? =
        withContext(controlDispatcher) {
            debianService?.let { service ->
                withContext(Dispatchers.IO) { service.querySearchFiles(rootPath, query, limit) }
            }
        }

    suspend fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo>? =
        withContext(controlDispatcher) {
            debianService?.let {
                withContext(Dispatchers.IO) { it.queryRecentFiles(rootPath, limit) }
            }
        }

    fun resizeTtyWindow(target: Int, columns: Int, rows: Int) {
        try {
            ikoiService?.resizeTtyWindow(target, columns, rows)
        } catch (e: Exception) {
            Log.w(TAG, "Could not share updated tty window size with ikoiService.")
        }
    }

    fun setTime() {
        val time = Date().getTime() // to the millisecond
        val coarseTime = time / 60000 * 60 // to the minute
        try {
            ikoiService?.setTime(coarseTime)
        } catch (e: Exception) {
            Log.w(TAG, "Could not share current time with ikoiService.")
        }
    }

    val remoteDesktop: InstalledImage.RemoteDesktop?
        get() = image.koiConfig?.activeMachine?.remoteDesktop

    fun enablePortForwarding(port: Int, enable: Boolean) {
        portsStateManager.updateEnabledPort(port, enable)
        Log.d(TAG, "portsStateManager.updateEnabledPort($port, $enable)")
    }

    fun enableTransientAppPorts(comm: String, ports: IntArray?) {
        portsStateManager.enableTransientAppPorts(comm, ports)
    }

    fun enablePersistedApp(comm: String): Int {
        return portsStateManager.enablePersistedApp(comm)
    }

    fun updateEnabledApp(comm: String, enabled: Boolean) {
        portsStateManager.updateEnabledApp(comm, enabled)
    }

    private fun updatePortsState() {
        val activePorts = portsStateManager.getActivePorts()
        val enabledPorts = portsStateManager.getEnabledPorts()
        val enabledApps = portsStateManager.getEnabledApps()
        val openPorts =
            activePorts
                .mapNotNull { port ->
                    portsStateManager.getActivePortInfo(port)?.let {
                        OpenPort(
                            it.port,
                            it.comm,
                            portsStateManager.isPortAllowed(it.port, it.comm),
                        )
                    }
                }
                .toMutableList()
        val savedPorts = enabledPorts.subtract(activePorts)
        for (port in savedPorts) {
            openPorts.add(OpenPort(port, "", true))
        }
        for (app in enabledApps) {
            openPorts.add(OpenPort(-1, app, true))
        }
        _ports.value = openPorts
    }

    private fun startSftpServer(debianService: DebianServiceBase, vm: VirtualMachine) {
        val sftpToken = java.util.UUID.randomUUID().toString()
        val callback = SftpServerCallback(this, vm, sftpToken, debianService)

        try {
            debianService.startSftpServer(sftpToken, callback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to call startSftpServer", e)
        }
    }

    internal fun handleSftpServerStarted(
        port: Int,
        vm: VirtualMachine,
        sftpToken: String,
        startedService: DebianServiceBase,
    ) {
        if (debianService !== startedService) {
            Log.w(TAG, "VM instance changed or stopped before SFTP connect; ignoring")
            return
        }
        Log.d(TAG, "SFTP server started successfully on port ${port.toUInt()}")
        controllerScope.launch(Dispatchers.IO) {
            var pfd: ParcelFileDescriptor? = null
            var client: SftpClient? = null
            try {
                Log.d(TAG, "Connecting to SFTP server on port ${port.toUInt()}...")
                // vsock ports are unsigned 32-bit integers. Since Java/Kotlin Int is signed,
                // we represent it as a Long and mask it to treat it as unsigned.
                val unsignedPort = port.toLong() and 0xFFFFFFFFL
                pfd = vm.connectVsock(unsignedPort)

                client = SftpClient(pfd, sftpToken)
                pfd = null // Ownership transferred to SftpClient

                // Switch back to the control thread to safely modify
                // state and prevent races with stop() or VM restarts, maintaining the
                // single-threaded event loop model.
                withContext(controlDispatcher) {
                    if (debianService === startedService) {
                        val oldClient = _sftpClient.value
                        _sftpClient.value = client
                        client = null // Registered successfully, prevent closing in finally
                        oldClient?.close()
                        Log.d(TAG, "SFTP connection established and registered")
                    } else {
                        Log.w(TAG, "VM instance changed, closing stale SFTP client")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect to SFTP server", e)
            } finally {
                pfd?.close()
                client?.close()
            }
        }
    }

    private class FileSystemObserverCallback(eventsFlow: MutableSharedFlow<Set<String>>) :
        IFileSystemObserverCallback.Stub() {
        private val flowRef = java.lang.ref.WeakReference(eventsFlow)

        @RequiresNoPermission
        override fun onFileSystemEvents(parentPaths: Array<out String>?) {
            if (parentPaths.isNullOrEmpty()) return
            val flow = flowRef.get() ?: return
            Log.d(TAG, "Received file system events for ${parentPaths.size} directories")
            flow.tryEmit(parentPaths.toSet())
        }
    }

    private class SftpServerCallback(
        controller: GuestAgentController,
        private val vm: VirtualMachine,
        private val sftpToken: String,
        startedService: DebianServiceBase,
    ) : com.android.virtualization.debian.aidl.ISftpServerCallback.Stub() {
        private val controllerRef = java.lang.ref.WeakReference(controller)
        private val serviceRef = java.lang.ref.WeakReference(startedService)

        @RequiresNoPermission
        override fun onSftpServerStarted(port: Int) {
            val controller = controllerRef.get() ?: return
            val service = serviceRef.get() ?: return
            try {
                controller.controlExecutor.execute {
                    controller.handleSftpServerStarted(port, vm, sftpToken, service)
                }
            } catch (e: RejectedExecutionException) {
                Log.w(TAG, "Control executor shut down; ignoring SFTP server start", e)
            }
        }

        @RequiresNoPermission
        override fun onSftpServerFailed(reason: String) {
            Log.e(TAG, "SFTP server failed to start: $reason")
        }
    }

    companion object {
        private const val TAG = "GuestAgentController"
        private const val INOTIFY_BUFFER_CAPACITY = 64
    }
}
