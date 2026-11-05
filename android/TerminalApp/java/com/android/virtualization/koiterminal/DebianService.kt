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

import android.annotation.RequiresNoPermission
import android.content.Context
import android.content.Intent
import android.os.RemoteException
import android.system.virtualizationcommon.IGuestAgent
import android.system.virtualmachine.VirtualMachine
import android.util.Log
import android.util.Base64
import androidx.annotation.Keep
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.debian.aidl.IDebianService
import com.android.virtualization.debian.aidl.IFileSystemObserverCallback
import com.android.virtualization.debian.aidl.ISftpServerCallback
import com.android.virtualization.debian.aidl.IkoiService
import com.android.virtualization.debian.aidl.IkoiHostCallback
import com.android.virtualization.debian.aidl.IVmActivePortListener
import com.android.virtualization.debian.aidl.IVmLogCallback
import com.android.virtualization.debian.aidl.IVmUrlCallback
import com.android.virtualization.debian.aidl.IVmUrlResponseCallback
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import com.android.virtualization.koiterminal.Constants.TAG
import com.android.virtualization.koiterminal.ForwarderHost.ForwardingCallbackImpl
import com.android.virtualization.koiterminal.ForwarderHostSetup
import com.android.virtualization.koiterminal.Socks5Setup
import com.android.virtualization.koiterminal.new2.core.VmUriHandler
import com.android.virtualization.koiterminal.new2.ui.MainActivity
import com.android.virtualization.koiterminal.new2.ui.main.NetworkConnection
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal class DebianService(
    private val context: Context,
    private val scope: CoroutineScope,
    private val image: InstalledImage,
    private val vm: VirtualMachine,
    private val guestAgent: IGuestAgent,
    private val ikoiService: IkoiService?,
    private val service: IDebianService,
) : DebianServiceBase {
    private val portsStateManager: PortsStateManager = PortsStateManager.getInstance(context)
    private val portsStateListener: PortsStateManager.Listener =
        object : PortsStateManager.Listener {
            override fun onPortsStateUpdated(oldActivePorts: Set<Int>, newActivePorts: Set<Int>) {
                updateListeningPorts()
            }
        }
    val koiService = KoiService(context, scope, image, vm, ikoiService)
    private val vmActivePortsListener = VmActivePortsListener(portsStateManager)
    private val vmUriHandler = VmUriHandler.getInstance(context)
    private val vmUrlCallback = VmUrlCallback(vmUriHandler, context.applicationContext)
    private var autoForwardUrlsJob: Job? = null
    private val activeLogSources = java.util.concurrent.CopyOnWriteArraySet<String>()

    init {
        portsStateManager.registerListener(portsStateListener)
        updateListeningPorts()
        val sharedPref = context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        val currentNetwork = SettingsViewModel.networkConnectionPref(sharedPref)
        val socks5Delegate = SettingsViewModel.socks5DelegatePref(sharedPref)
        val socks5LoopbackOk = SettingsViewModel.socks5LoopbackOkPref(sharedPref)
        val isDelegate = currentNetwork == NetworkConnection.DELEGATE_SOCKS5
        val isManaged = currentNetwork == NetworkConnection.MANAGED_SOCKS5
        val enableSocks5 = isDelegate || isManaged
        val socks5 = Socks5Setup(
            delegated = if (isDelegate) socks5Delegate else 0,
            loopback = socks5LoopbackOk,
            udp = false,
            multicast = false,
            timeout_ms = 10000,
        )

        scope.launch(Dispatchers.IO) {
            try {
                val setup = ForwarderHostSetup(koiService.getRcServicesAndSetupGuest(enableSocks5), socks5)
                ForwarderHost.run(0, setup, ForwarderHostCallback(service, vm))
            } catch (e: Exception) {
                Log.d(TAG, "Exception from JNI", e)
            }
        }
        service.setVmActivePortListener(vmActivePortsListener)

        autoForwardUrlsJob =
            scope.launch(Dispatchers.IO) {
                combine(vmUriHandler.autoForwardUrls, vmUriHandler.urlForwarderPrompted) {
                        autoForward,
                        prompted ->
                        autoForward || !prompted
                    }
                    .collect { shouldRegister ->
                        try {
                            if (shouldRegister) {
                                service.setVmUrlCallback(vmUrlCallback)
                            } else {
                                service.setVmUrlCallback(null)
                            }
                        } catch (e: RemoteException) {
                            Log.e(TAG, "Failed to update URL callback: " + e.javaClass.simpleName)
                        }
                    }
            }
    }

    override fun shutdownDebian(): Boolean {
        try {
            guestAgent.shutdownAsync()
            return true
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from shutdownDebian()", e)
            return false
        }
    }

    override fun setAvailableStorageBytes(availableBytes: Long): Boolean {
        try {
            service.requestStorageBalloon(availableBytes)
            return true
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from setAvailableStorageBytes()", e)
            return false
        }
    }

    override fun startStreamingLogs(source: String) {
        Log.d(TAG, "startStreamingLogs called for source: $source")
        try {
            service.startStreamingLogs(source, VmLogCallback(source))
            activeLogSources.add(source)
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception while starting log streaming for $source", e)
        }
    }

    override fun startSftpServer(sftpToken: String, callback: ISftpServerCallback) {
        Log.d(TAG, "calling startSftpServer")
        try {
            service.startSftpServer(sftpToken, callback)
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from startSftpServer()", e)
        }
    }

    override fun setFileSystemObserver(observer: IFileSystemObserverCallback?) {
        Log.d(TAG, "calling setFileSystemObserver")
        try {
            service.setFileSystemObserver(observer)
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from setFileSystemObserver()", e)
        }
    }

    override fun querySearchFiles(
        rootPath: String,
        query: String,
        limit: Int,
    ): List<SearchFileInfo>? {
        Log.d(TAG, "calling querySearchFiles")
        return try {
            service.querySearchFiles(rootPath, query, limit)
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from querySearchFiles(): " + e.javaClass.simpleName)
            null
        }
    }

    override fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo>? {
        Log.d(TAG, "calling queryRecentFiles")
        try {
            return service.queryRecentFiles(rootPath, limit)
        } catch (e: RemoteException) {
            Log.e(TAG, "Exception from queryRecentFiles(): " + e.javaClass.simpleName)
            return null
        }
    }

    override fun stop() {
        autoForwardUrlsJob?.cancel()
        autoForwardUrlsJob = null
        vmUriHandler.clearPendingRequests()
        portsStateManager.unregisterListener(portsStateListener)
        try {
            service.setVmUrlCallback(null)
            service.setFileSystemObserver(null)
            service.setVmActivePortListener(null)
            activeLogSources.forEach { source -> service.startStreamingLogs(source, null) }
        } catch (e: RemoteException) {
            // Guest VM has terminated already. The kernel binder driver closed all remote handles
            // so there's no GC leak to worry about.
            Log.e(TAG, "Failed to unregister callbacks on stop", e)
        }
        activeLogSources.clear()
        ForwarderHost.shutdown()
    }

    private class VmLogCallback(private val source: String) : IVmLogCallback.Stub() {
        @RequiresNoPermission
        override fun onLogLine(line: String) {
            Log.i("GuestLog:$source", line)
        }
    }

    private class VmActivePortsListener(private val portsStateManager: PortsStateManager) :
        IVmActivePortListener.Stub() {
        override fun reportActivePorts(ports: List<IVmActivePortListener.ActivePort>) {
            val portsList: List<com.android.virtualization.koiterminal.ActivePort> = ports.map {
                com.android.virtualization.koiterminal.ActivePort(it.port, it.comm)
            }
            portsStateManager.updateActivePorts(portsList)
        }
    }

    private class VmUrlCallback(
        private val vmUriHandler: VmUriHandler,
        private val appContext: Context,
    ) : IVmUrlCallback.Stub() {
        @RequiresNoPermission
        override fun openUrl(url: String, responseCallback: IVmUrlResponseCallback) {
            Log.d(TAG, "Received openUrl request")
            val autoForwardUrls = vmUriHandler.autoForwardUrls.value
            val urlForwarderPrompted = vmUriHandler.urlForwarderPrompted.value
            if (autoForwardUrls) {
                vmUriHandler.openUrlImmediately(url, responseCallback)
            } else if (!urlForwarderPrompted) {
                vmUriHandler.enqueuePendingRequest(url, responseCallback)
                promptUrlForwarding()
            } else {
                try {
                    responseCallback.onUrlHandled(false)
                } catch (e: RemoteException) {
                    Log.e(TAG, "Failed to send openUrl response: " + e.javaClass.simpleName)
                }
            }
        }

        private fun promptUrlForwarding() {
            val intent =
                Intent(appContext, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_PROMPT_URL_FORWARDING
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            appContext.startActivity(intent)
        }
    }

    @Keep
    private class ForwarderHostCallback(private val service: IDebianService, vm: VirtualMachine) : ForwardingCallbackImpl(vm) {
        override fun onForwardingRequestReceived(guestTcpPort: Int, vsockPort: Int) {
            // Note: now guaranteed to be listening the vsock connection on return
            try {
                Log.d(TAG, "service.requestForwarding($guestTcpPort, $vsockPort)")
                service.requestForwarding(guestTcpPort, vsockPort)
                Log.d(TAG, "service.requestForwarding($guestTcpPort, $vsockPort) done")
            } catch (e: RemoteException) {
                Log.e(
                    TAG,
                    "Exception from requestForwarding(), guestTcpPort=${guestTcpPort}, vsockPort=${vsockPort}",
                    e,
                )
            }
        }
    }

    private fun updateListeningPorts() {
        val activePorts: Set<Int> = portsStateManager.getActivePorts()
        val ports =
            activePorts
                .filter { port ->
                    val comm = portsStateManager.getActivePortInfo(port)?.comm ?: ""
                    portsStateManager.isPortAllowed(port, comm)
                }
                .toIntArray()
        ForwarderHost.updateListeningPorts(ports)
    }
}

internal class KoiService(
    private val context: Context,
    private val scope: CoroutineScope,
    private val image: InstalledImage,
    private val vm: VirtualMachine,
    private val service: IkoiService?,
) {
    private val callback = KoiHostCallback()

    init {
        service?.let { service ->
            service.registerHostCallback(callback)
            // Remote display
            scope.launch(Dispatchers.IO) {
                try {
                    // If remote display unknown, query from VM
                    val proto = image.koiConfig?.activeMachine?.remoteDesktop?.proto
                    if (proto != IkoiService.RD_UNKNOWN && proto != IkoiService.RD_NONE) return@launch
                    // Generate password. Max 255+\0 for rdp, truncated 8(!!) for vnc
                    val passBytes = ByteArray(192)
                    SecureRandom().nextBytes(passBytes)
                    var pass = Base64.encodeToString(passBytes, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE) ?: ""
                    if (pass.length != 256) {
                        throw RuntimeException("pass length: ${pass.length} != 256")
                    }
                    // Query from VM
                    val remoteDesktop = try {
                        service.setRemoteDesktopCredentials(pass)
                    } catch (e: Exception) {
                        Log.d(TAG, "Exception setting up remote display credentials", e)
                        return@launch
                    }
                    Log.d(TAG, "Got remoteDesktop from VM: ${remoteDesktop.success}, ${remoteDesktop.proto}, ${remoteDesktop.port}")
                    if (!remoteDesktop.success) return@launch
                    // Save to KoiConfig
                    when (remoteDesktop.proto) {
                        IkoiService.RD_NONE -> { pass = "" }
                        IkoiService.RD_RDP -> { pass = pass.substring(0..<255) }
                        IkoiService.RD_VNC -> { pass = pass.substring(0..<8) } // VNC has abysmal password security. They truncate it to 8 chars.
                        else -> { return@launch } // Do nothing. Includes IkoiService.RD_UNKNOWN
                    }
                    image.setRemoteDesktop(InstalledImage.RemoteDesktop(remoteDesktop.proto, remoteDesktop.port, pass))
                    Log.d(TAG, "Current image.koiConfig: ${image.koiConfig}")
                } catch (e: Exception) {
                    Log.d(TAG, "Exception from setting up remote display", e)
                }
            }
        }
    }

    val remoteDesktop: InstalledImage.RemoteDesktop?
        get() = image.koiConfig?.activeMachine?.remoteDesktop

    fun getRcServicesAndSetupGuest(enableSocks5: Boolean): IntArray {
        return if (service == null) {
            intArrayOf()
        } else {
            val services = mutableListOf<Int>()
            if (enableSocks5) {
                service.openReverseConnectedPort(ForwarderHost.defaults.SOCKS5_PORT)
                services.add(ForwarderHost.defaults.REVCONN_SOCKS5_PROXY)
            }
            services.toIntArray()
        }
    }

    @Keep
    private class KoiHostCallback() : IkoiHostCallback.Stub() {
        override fun requestReverseConnection(vsockPort: Int) {
            ForwarderHost.requestReverseConnection(vsockPort)
        }
    }

    companion object {
        const val RD_SHARE_DIR = "remote_desktop"
        const val RD_SHARE_RDP = "koi.rdp"
    }
}
