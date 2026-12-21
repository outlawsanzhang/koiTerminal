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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.StatFs
import android.system.virtualizationcommon.IGuestAgent
import android.system.virtualizationservice.DisplayConfig
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineCallback
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.system.virtualmachine.VirtualMachineException
import android.system.virtualmachine.VirtualMachineManager
import android.util.Log
import com.android.virtualization.debian.aidl.IDebianService
import com.android.virtualization.debian.aidl.IkoiService
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import com.android.virtualization.koiterminal.AndroidToVmBridge
import com.android.virtualization.koiterminal.Application
import com.android.virtualization.koiterminal.CertificateUtils
import com.android.virtualization.koiterminal.ConfigJson
import com.android.virtualization.koiterminal.Constants
import com.android.virtualization.koiterminal.Constants.adjustTimeout
import com.android.virtualization.koiterminal.GraphicsManager
import com.android.virtualization.koiterminal.InstalledImage
import com.android.virtualization.koiterminal.InstalledImage.Companion.roundUp
import com.android.virtualization.koiterminal.NoLogger
import com.android.virtualization.koiterminal.ConsoleIOManager
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.SftpClient
import com.android.virtualization.koiterminal.new2.ui.main.NetworkConnection
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import com.android.virtualization.koiterminal.new2.ui.main.TerminalViewModel
import com.android.virtualization.koiterminal.new2.util.LoggingMutableStateFlow
import java.io.IOException
import java.lang.NoSuchMethodError
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VmController is the singleton orchestrator that handles VM lifecycle events.
 *
 * <p>Architectural note:
 * <ul>
 * <li>Single threaded event loop instead of locking/mutexes.
 * <li>Blocking IPC calls or disk I/O are offloaded to an IO dispatcher to prevent blocking the
 *   control thread.
 * <li>Re-verify instance pointers after resuming from an offloaded IO coroutine.
 * </ul>
 */
@SuppressLint("StaticFieldLeak")
object VmController {
    private const val TAG = Constants.TAG

    private lateinit var context: Context
    internal var consoleIO: ConsoleIOManager? = null
        private set
    private val vmExecutor = Executors.newSingleThreadExecutor()
    private val vmDispatcher = vmExecutor.asCoroutineDispatcher()
    // Internal visibility allows VmCallback listener to queue callback events onto this dispatcher.
    internal val repositoryScope = CoroutineScope(SupervisorJob() + vmDispatcher)
    // TODO(b/522513314): Rewrite persistent singleton states (_vmState, virtualMachine)
    // into multi-instance aware session maps keyed by Window Task ID to prevent state pollution
    // and image storage file lock deadlocks across multi-window executions.
    private val _vmState = LoggingMutableStateFlow<VmState>(MutableStateFlow(VmState.Ready), TAG)
    val vmState: StateFlow<VmState> = _vmState.asStateFlow()
    val ttydReadyState: StateFlow<Boolean> =
        _vmState
            .map { vmState ->
                when (val it = vmState) {
                    is VmState.Running -> { it.terminalAddress != null }
                    else -> { false }
                }
            }
            .stateIn(
                scope = repositoryScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = false,
            )

    private val _sharedFolders = MutableStateFlow<List<String>>(emptyList())
    val sharedFolders: StateFlow<List<String>> = _sharedFolders.asStateFlow()

    class OomException : RuntimeException("VM died due to OOM")

    private val _sessionDiscarded = MutableSharedFlow<String>()
    val sessionDiscarded: SharedFlow<String> = _sessionDiscarded.asSharedFlow()

    internal val _guestAgentController = MutableStateFlow<GuestAgentController?>(null)
    private val _useVirtioConsole = MutableStateFlow(false)
    val useVirtioConsole: StateFlow<Boolean> = _useVirtioConsole.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val ports: StateFlow<List<OpenPort>> =
        _guestAgentController
            .flatMapLatest { controller ->
                // If controller is null, emit a flow containing null
                controller?.ports ?: flowOf(emptyList())
            }
            .stateIn(
                scope = repositoryScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList(),
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    val sftpClient: StateFlow<SftpClient?> =
        combine(_guestAgentController, _vmState) { controller, vmState -> controller to vmState }
            .flatMapLatest { (controller, vmState) ->
                if (
                    controller == null ||
                        (vmState !is VmState.Running && vmState !is VmState.Starting)
                ) {
                    flowOf(null)
                } else {
                    controller.sftpClient
                }
            }
            .stateIn(scope = repositoryScope, started = SharingStarted.Eagerly, initialValue = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val fileSystemEvents: SharedFlow<Set<String>> =
        _guestAgentController
            .flatMapLatest { controller -> controller?.fileSystemEvents ?: emptyFlow() }
            .shareIn(
                scope = repositoryScope,
                started = SharingStarted.WhileSubscribed(5000),
                replay = 0,
            )

    @Volatile
    var virtualMachine: VirtualMachine? = null
        private set

    private var vmConfig: VirtualMachineConfig? = null
        private set

    private var vmConfigJson: ConfigJson? = null
        private set

    private lateinit var usbDenylist: UsbDenylist
    private val attachedUsbDevices = Collections.synchronizedSet(mutableSetOf<UsbDevice>())

    // Active reference to the network discovery countdown coroutine.
    // Explicitly cancelled on clean VM teardown or successful boot to prevent trailing timeout
    // errors.
    private var discoveryTimeoutJob: Job? = null
    private var usbPreferenceJob: Job? = null

    private val sharedPreferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            if (key == SettingsViewModel.KEY_USB_PASSTHROUGH) {
                val enabled =
                    sharedPreferences.getBoolean(SettingsViewModel.KEY_USB_PASSTHROUGH, false)
                onUsbPassthroughPreferenceChanged(enabled)
            }
        }

    fun initialize(context: Context) {
        this.context = context.applicationContext
        this.usbDenylist = UsbDenylist(this.context)
        val key = CertificateUtils.createOrGetKey()
        CertificateUtils.writeCertificateToFile(this.context, key.certificate)
        loadSharedFolders()
    }

    private fun loadSharedFolders() {
        _sharedFolders.value = SafUriResolver.getSharedFolders(context).sorted()
    }

    fun reset() {
        if (
            _vmState.value == VmState.Stopped ||
                _vmState.value is VmState.Error ||
                _vmState.value == VmState.Rebooting
        ) {
            _vmState.value = VmState.Ready
        }
    }

    fun enablePortForwarding(port: Int, enable: Boolean) {
        repositoryScope.launch { _guestAgentController.value?.enablePortForwarding(port, enable) }
    }

    fun enableTransientAppPorts(comm: String, ports: IntArray?) {
        repositoryScope.launch { _guestAgentController.value?.enableTransientAppPorts(comm, ports) }
    }

    // Executes synchronously on the caller's thread because callers require an immediate Int
    // return.
    // Safe because underlying PortsStateManager is thread-safe on its own.
    fun enablePersistedApp(comm: String): Int {
        return _guestAgentController.value?.enablePersistedApp(comm) ?: 0
    }

    fun updateEnabledApp(comm: String, enabled: Boolean) {
        repositoryScope.launch { _guestAgentController.value?.updateEnabledApp(comm, enabled) }
    }

    val graphicsAccelerationType: GraphicsManager.AccelerationType
        get() = GraphicsManager.getInstance(context).accelerationType

    val isGraphicsAccelerationSupported: Boolean
        get() = GraphicsManager.getInstance(context).isGfxstreamSupported

    fun isGfxstreamEnabled(): Boolean = GraphicsManager.getInstance(context).isGfxstreamEnabled()

    fun setGraphicsAccelerationType(type: GraphicsManager.AccelerationType) {
        GraphicsManager.getInstance(context).accelerationType = type
    }

    fun shutdownVm() {
        repositoryScope.launch { _guestAgentController.value?.shutdownVm() }
    }

    suspend fun querySearchFiles(
        rootPath: String,
        query: String,
        limit: Int,
    ): List<SearchFileInfo>? {
        return _guestAgentController.value?.querySearchFiles(rootPath, query, limit)
    }

    fun getSftpClient(): SftpClient? {
        val state = _vmState.value
        if (state !is VmState.Running && state !is VmState.Starting) {
            return null
        }
        return sftpClient.value
    }

    suspend fun queryRecentFiles(rootPath: String, limit: Int): List<RecentFileInfo>? {
        return _guestAgentController.value?.queryRecentFiles(rootPath, limit)
    }

    fun setMemoryBalloonPercent(percent: Int) {
        repositoryScope.launch {
            val vm = virtualMachine ?: return@launch
            Log.d(TAG, "Setting memory balloon to $percent%")
            withContext(Dispatchers.IO) {
                try {
                    vm.setMemoryBalloonByPercent(percent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to set memory balloon to $percent%", e)
                } catch (e: NoSuchMethodError) {
                    Log.w(TAG, "Set memory balloon not permitted", e)
                }
            }
        }
    }

    fun pullClipboardFromGuest() {
        repositoryScope.launch { _guestAgentController.value?.pullClipboardFromGuest() }
    }

    fun pushClipboardToGuest() {
        repositoryScope.launch { _guestAgentController.value?.pushClipboardToGuest() }
    }

    fun requestSessionDiscard(sessionId: String) {
        repositoryScope.launch { _sessionDiscarded.emit(sessionId) }
    }

    fun resizeTtyWindow(columns: Int, rows: Int) {
        val target = vmConfigJson?.getConsoleInputDevice() ?: ConfigJson.DEFAULT_CONSOLE_INPUT_DEVICE
        val targetEnum = when (target) {
            "hvc0" -> IkoiService.TTY_HVC0
            "ttyS0" -> IkoiService.TTY_TTYS0
            else -> IkoiService.TTY_HVC0
        }
        _guestAgentController.value?.resizeTtyWindow(targetEnum, columns, rows)
    }

    // It should add and then remove a display to reflect the change.
    fun resizeDisplay(width: Int, height: Int, dpi: Int, refreshRate: Int) {
        repositoryScope.launch {
            val vm = virtualMachine ?: return@launch
            try {
                val displays = vm.getDisplays()
                if (displays.isNotEmpty()) {
                    val oldDisplay = displays[0]
                    if (
                        oldDisplay.config.width == width &&
                            oldDisplay.config.height == height &&
                            oldDisplay.config.refreshRate == refreshRate
                    ) {
                        return@launch
                    }
                }
                val config = DisplayConfig()
                config.width = width
                config.height = height
                config.horizontalDpi = dpi
                config.verticalDpi = dpi
                config.refreshRate = refreshRate
                vm.addDisplay(config)
                if (displays.isNotEmpty()) {
                    val oldDisplay = displays[0]
                    vm.removeDisplay(oldDisplay.id)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to resize display", e)
            }
        }
    }

    private fun onBridgeError(vm: VirtualMachine, message: String) {
        repositoryScope.launch {
            if (vm == virtualMachine) {
                handleVmError(vm, message)
            }
        }
    }

    val remoteDesktop: InstalledImage.RemoteDesktop?
        get() = _guestAgentController.value?.remoteDesktop

    fun start(customConfigPath: String? = null) {
        if (_vmState.value is VmState.Running || _vmState.value is VmState.Starting) return

        val sharedPref =
            context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        val consoleType =
            sharedPref.getString(
                SettingsViewModel.KEY_CONSOLE_TYPE,
                SettingsViewModel.DEFAULT_CONSOLE_TYPE,
            )

        val intent = Intent(context, VmService::class.java)
        context.startForegroundService(intent)
        repositoryScope.launch {
            if (_vmState.value == VmState.Stopping) {
                Log.d(TAG, "Waiting for previous VM to stop...")
                _vmState.first { it == VmState.Stopped || it is VmState.Error }
                Log.d(TAG, "Previous VM stopped. Proceeding with start.")
            }
            if (_vmState.value is VmState.Running || _vmState.value is VmState.Starting)
                return@launch

            _vmState.value = VmState.Starting
            // Clear any references to a previously running VM immediately when starting a
            // new VM. This ensures we do not process older callbacks for this new run.
            virtualMachine = null
            try {
                val image = InstalledImage.getDefault(context)
                val configPath =
                    if (customConfigPath != null) java.nio.file.Paths.get(customConfigPath)
                    else image.configPath
                // TODO(b/519937376): Investigate VM hang during split-screen when hugepages is
                // enabled.
                // Force disable hugepages to prevent VM hang during split screen.
                // 1. Symptom: Entering split-screen mode triggers 'khugepaged' thread inside
                // guest kernel
                //    to consume 100% CPU, freezing the VM and locking console access.
                // 2. Reason for overriding in code: To support backward compatibility with
                // already
                //    deployed guest images that might still have hugepages enabled in their
                // vm_config.json.
                val json = ConfigJson.from(context, configPath).disableHugepages().setSharedPaths(arrayOf()) // drop all shared paths for now. TODO: implement control
                vmConfigJson = json
                val effectiveUseVirtioConsole =
                    json.use_virtio_console
                        ?: (consoleType == SettingsViewModel.CONSOLE_TYPE_VIRTIO_CONSOLE)
                _useVirtioConsole.value = effectiveUseVirtioConsole
                val configBuilder = json.toConfigBuilder(context)
                Log.d(TAG, "image.isAidlGuestAgent=${image.isAidlGuestAgent()}")
                if (effectiveUseVirtioConsole) {
                    configBuilder.setVmConsoleInputSupported(true)
                }
                // Read wayland bridge setting early to pass to ConfigJson
                var waylandBridgeEnabled = false
                if (Application.waylandBridgeAvailable) {
                    waylandBridgeEnabled =
                        sharedPref.getBoolean(SettingsViewModel.KEY_WAYLAND_BRIDGE, false)
                }

                val customImageConfigBuilder =
                    json.toCustomImageConfigBuilder(context, waylandBridgeEnabled)

                _guestAgentController.value?.stop()
                _guestAgentController.value =
                    GuestAgentController(context, image, repositoryScope)

                // Order of priority for setting VM memory size:
                //  1. shared pref (set by user)
                //  2: config setting (either vm_config.json or from custom path)
                //     `json` object is read from the appropriate config path already
                //  3: fallback calculation of min(1/2 host memory, 4gb)
                val sharedPrefMemoryMiB = sharedPref.getInt(SettingsViewModel.KEY_MEMORY_MIB, 0)

                val memoryMib =
                    json.getMemoryMiB().let {
                        if (sharedPrefMemoryMiB == 0) {
                            if (it != 0) it
                            else SettingsViewModel.calculateDefaultMemoryMiB(context)
                        } else {
                            sharedPrefMemoryMiB
                        }
                    }
                // If there was no shared pref value, set it. This avoids redundant calculations on
                // subsequent boots, and also propagates the value to e.g. UI
                if (sharedPrefMemoryMiB == 0) {
                    sharedPref.edit().putInt(SettingsViewModel.KEY_MEMORY_MIB, memoryMib).apply()
                }
                configBuilder.setMemoryBytes(memoryMib.toLong() * 1024 * 1024)

                // Network specified in settings, but if VM config denies it, we treat it as denied
                if (customImageConfigBuilder.build().useNetwork()) {
                    val network: NetworkConnection = SettingsViewModel.networkConnectionPref(sharedPref)
                    if (network != NetworkConnection.FULL) {
                        customImageConfigBuilder.useNetwork(false)
                    }
                }

                if (customConfigPath == null) {
                    if (waylandBridgeEnabled) {
                        customImageConfigBuilder.addParam("wayland_bridge=true")
                    }
                    if (true) { // Flags.vhostUserNetwork()
                        val userspaceNetworkEnabled =
                            sharedPref.getBoolean(SettingsViewModel.KEY_USERSPACE_NETWORK, false)
                        if (userspaceNetworkEnabled) {
                            customImageConfigBuilder.addParam("vhost_user_network=true")
                        }
                    }
                    // Convert rootfs disk into a sparse file for storage ballooning.
                    withContext(Dispatchers.IO) { truncateDiskIfNecessary(image) }

                    if (_vmState.value != VmState.Starting) {
                        Log.i(TAG, "VM start aborted before creation. State: ${_vmState.value}")
                        return@launch
                    }

                    if (image.hasBackup()) {
                        customImageConfigBuilder.addDisk(
                            VirtualMachineCustomImageConfig.Disk.RWDisk(image.backupFile.toString())
                        )
                    }

                    // Override config for Display
                    setDisplayConfig(customImageConfigBuilder)
                    setGpuConfig(context, customImageConfigBuilder, waylandBridgeEnabled)
                    customImageConfigBuilder.setAudioConfig(
                        VirtualMachineCustomImageConfig.AudioConfig.Builder()
                            .setUseSpeaker(true)
                            .setUseMicrophone(true)
                            .build()
                    )
                } else {
                    Log.i(TAG, "Custom config provided; skipping disk, and UI overrides.")
                    // Ensure console logging is enabled even if not in JSON
                    configBuilder.setVmOutputCaptured(true)
                    val currentParams = json.params
                    if (currentParams == null || !currentParams.contains("console=")) {
                        customImageConfigBuilder.addParam("console=ttyS0")
                        Log.i(TAG, "Injected console=ttyS0 for guest logging.")
                    }
                    if (currentParams == null || !currentParams.contains("earlycon")) {
                        customImageConfigBuilder.addParam("earlycon")
                        Log.i(TAG, "Injected earlycon for guest logging.")
                    }
                }
                configBuilder.setCustomImageConfig(customImageConfigBuilder.build())

                var config = configBuilder.build()
                Log.d(TAG, "VM Config: $config")

                val vmm = context.getSystemService(VirtualMachineManager::class.java)!!
                val vmName = config.customImageConfig!!.name!!

                var callback = VmCallback(context, vmName)
                virtualMachine = null
                val try_start = suspend {
                // We must unconditionally delete the VM directory before calling create().
                // vmm.get() can fail (throwing VirtualMachineException) if the VM directory
                // exists but its contents are corrupted or incomplete (e.g., missing instance_id
                // due to an interrupted creation in a previous run). If we only rely on get()
                // to trigger deletion, these orphaned directories will be left behind, causing
                // vmm.create() to fail with a "VirtualMachineException: virtual machine already
                // exists".
                // Thus, we stop it if running, ignore any get() errors, and always call delete().
                val vm =
                    withContext(Dispatchers.IO) {
                        try {
                            vmm.get(vmName)?.let {
                                if (it.status != VirtualMachine.STATUS_STOPPED) {
                                    Log.i(TAG, "Stopping existing VM: $vmName")
                                    it.stop()
                                }
                            }
                        } catch (e: VirtualMachineException) {
                            /* ignore */
                        }
                        try {
                            vmm.delete(vmName)
                        } catch (e: VirtualMachineException) {
                            /* ignore */
                        }
                        vmm.create(vmName, config)
                    }

                if (_vmState.value != VmState.Starting) {
                    Log.i(TAG, "VM start aborted after creation. State: ${_vmState.value}")
                    withContext(Dispatchers.IO) {
                        try {
                            vmm.delete(vmName)
                        } catch (e: VirtualMachineException) {
                            /* ignore */
                        }
                    }
                } else {

                virtualMachine = vm
                consoleIO = NoLogger.setup(context, vm, Executors.newFixedThreadPool(2))

                callback = VmCallback(context, vmName)

                vm.setCallback(vmExecutor, callback)
                vm.run()
                vmConfig = config
                } // else (VmState.Starting)
                } // let try_start = 
                
                try {
                    try_start()
                    if (virtualMachine == null) return@launch
                } catch (e: VirtualMachineException) {
                    // Check for denied Network permission (on GrapheneOS)
                    val serviceSpecificException = e.cause
                    if (serviceSpecificException?.message?.contains(Regex("""does not have the android\.permission\.INTERNET permission""")) == true) {
                        // Override network to false
                        customImageConfigBuilder.useNetwork(false)
                        configBuilder.setCustomImageConfig(customImageConfigBuilder.build())
                        config = configBuilder.build()
                        // try again
                        try_start()
                        if (virtualMachine == null) return@launch
                    } else {
                        throw e
                    }
                }
                val vm = virtualMachine!!

                Log.i(TAG, "VM is running")
                registerUsbPreferenceListener()
                if (isUsbPassthroughEnabled()) {
                    usbPreferenceJob?.cancel()
                    usbPreferenceJob =
                        repositoryScope.launch(Dispatchers.IO) {
                            registerUsbHotplugReceiver(vm)
                            attachAllUsbDevices(vm)
                        }
                }

                if (canUseTtydOverVsock()) {
                    Log.i(TAG, "Connect to ttyd using vsock")
                    val bridge =
                        AndroidToVmBridge(
                            virtualMachine!!,
                            errorCallback = { message -> onBridgeError(vm, message) },
                        )
                    val bridgePort = bridge.start()
                    if (bridgePort == null) {
                        Log.e(TAG, "Failed to start bridge")
                        _vmState.value = VmState.Error("Failed to start bridge")
                    } else {
                        Log.i(TAG, "vsock bridge started on localhost:$bridgePort")
                        updateVmStateToRunning(
                            VmState.Running(
                                TerminalAddress("localhost", bridgePort, bridge.secretKey)
                            )
                        )
                    }
                } else {
                    Log.d(TAG, "VM considered running once console IO is ready")
                    updateVmStateToRunning(
                        VmState.Running(null)
                    )
                }

                val timeoutSec = adjustTimeout(json.getBootTimeoutSecs().toLong())

                if (!ttydReadyState.value) {
                    if (context.resources.getBoolean(R.bool.soong_generated_cidata)) {
                        discoveryTimeoutJob = repositoryScope.launch {
                            delay(TimeUnit.SECONDS.toMillis(timeoutSec.toLong()))
                            if (_vmState.value == VmState.Starting) {
                                _vmState.value =
                                    VmState.Error(
                                        RuntimeException("Timed out waiting for terminal service")
                                    )
                            }
                        }
                    } else {
                        startTtydDiscovery(vm, timeoutSec.toLong())
                    }
                }
            } catch (e: Exception) {
                handleVmError(virtualMachine, "Failed to start VM", e)
            }
        }
    }

    private fun setGpuConfig(
        context: Context,
        builder: VirtualMachineCustomImageConfig.Builder,
        waylandBridgeEnabled: Boolean,
    ) {
        if (GraphicsManager.getInstance(context).isGfxstreamEnabled()) {
            builder.addParam("gfxstream_enabled")
            // Force Weston's pixman renderer on devices where the GL renderer crashes.
            // Scoped per-device via RRO (weston_force_pixman); weston_start reads this from the
            // cmdline.
            if (GraphicsManager.getInstance(context).isWestonForcePixman) {
                builder.addParam("weston_force_pixman")
            }
            val gpuConfigBuilder =
                VirtualMachineCustomImageConfig.GpuConfig.Builder()
                    .setRendererUseEgl(false)
                    .setContextTypes(arrayOf<String>("gfxstream-vulkan"))
                    // TODO(b/492372616): check if we need to set these features for kernel 6.12
                    .setRendererFeatures(
                        "VulkanDisableCoherentMemoryAndEmulate:enabled;VulkanAllocateHostVisibleAsUdmabuf:enabled;ExternalBlob:enabled"
                    )

            val pfd = Application.getWaylandSocketFileOPathFd(context)
            Log.i(TAG, "setGpuConfig: waylandSocketFd set to $pfd")
            if (pfd != null && waylandBridgeEnabled) {
                gpuConfigBuilder.setWaylandSocketFd(pfd)
            }

            builder.setGpuConfig(gpuConfigBuilder.build())
        }
    }

    private fun setDisplayConfig(builder: VirtualMachineCustomImageConfig.Builder) {
        // Set a placeholder display config to prevent gfxstream from crashing when it's enabled.
        // It will be replaced with the actual resolution once the surface is created.
        builder
            .setDisplayConfig(
                VirtualMachineCustomImageConfig.DisplayConfig.Builder()
                    .setWidth(1280)
                    .setHeight(720)
                    .setHorizontalDpi(160)
                    .setVerticalDpi(160)
                    .setRefreshRate(60)
                    .build()
            )
            .useKeyboard(true)
            .useMouse(true)
            .useTouch(true)
            .useTrackpad(true)
    }

    private fun startTtydDiscovery(vm: VirtualMachine, timeoutSecs: Long) {
        val executor = Executors.newSingleThreadExecutor()
        val nsdManager = context.getSystemService<NsdManager>(NsdManager::class.java)!!
        val queryInfo = NsdServiceInfo()
        queryInfo.serviceType = "_http._tcp"
        queryInfo.serviceName = "ttyd"

        var isDiscovered = false

        val callback =
            object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}

                override fun onServiceInfoCallbackUnregistered() {
                    executor.shutdown()
                }

                override fun onServiceLost() {}

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val hasUsableAddress = info.hostAddresses.any { !it.isLinkLocalAddress }

                    if (!hasUsableAddress) {
                        return
                    }

                    if (!isDiscovered) {
                        isDiscovered = true
                        try {
                            nsdManager.unregisterServiceInfoCallback(this)
                        } catch (e: IllegalArgumentException) {
                            // Ignore if already unregistered
                        }
                        val ipAddress =
                            info.hostAddresses
                                .firstOrNull { !it.isLinkLocalAddress }!!
                                .hostAddress!!
                        val port = info.port

                        repositoryScope.launch {
                            if (vm == virtualMachine && _vmState.value == VmState.Starting) {
                                discoveryTimeoutJob?.cancel()
                                updateVmStateToRunning(
                                    VmState.Running(TerminalAddress(ipAddress, port))
                                )
                            }
                        }
                    }
                }
            }

        nsdManager.registerServiceInfoCallback(queryInfo, executor, callback)

        discoveryTimeoutJob = repositoryScope.launch {
            try {
                delay(TimeUnit.SECONDS.toMillis(timeoutSecs))
                if (!isDiscovered) {
                    if (_vmState.value !is VmState.Running) {
                        _vmState.value =
                            VmState.Error(
                                RuntimeException("Timed out waiting for terminal service")
                            )
                    }
                }
            } finally {
                // Ensures NsdManager callback is reliably unregistered even if this coroutine
                // is cancelled mid-execution upon early VM teardown or successful connection.
                withContext(NonCancellable) {
                    try {
                        nsdManager.unregisterServiceInfoCallback(callback)
                    } catch (e: IllegalArgumentException) {
                        // Ignore if already unregistered
                    }
                }
            }
        }
    }

    private fun canUseTtydOverVsock(): Boolean {
        val buildId = InstalledImage.getDefault(context).buildInfo?.buildId ?: 0
        val FIRST_VERSION_SUPPORTS_TTYD_VSOCK = 5106
        return buildId >= FIRST_VERSION_SUPPORTS_TTYD_VSOCK
    }

    internal fun isStoppingOrStopped(vm: VirtualMachine): Boolean {
        return vm != virtualMachine ||
            _vmState.value == VmState.Stopping ||
            _vmState.value == VmState.Stopped
    }

    private fun cleanup(targetState: VmState) {
        discoveryTimeoutJob?.cancel()
        usbPreferenceJob?.cancel()
        _guestAgentController.value?.stop()
        unregisterUsbPreferenceListener()
        unregisterUsbHotplugReceiver()
        attachedUsbDevices.clear()
        virtualMachine = null
        TerminalViewModel.closeConsoleView()
        consoleIO = null
        _vmState.value = targetState
        vmConfig = null
        vmConfigJson = null
    }

    suspend fun initiateStop() =
        withContext(vmDispatcher) {
            if (_vmState.value == VmState.Stopped || _vmState.value == VmState.Stopping)
                return@withContext

            _vmState.value = VmState.Stopping
            val vm = virtualMachine
            if (vm == null || vm.status == VirtualMachine.STATUS_STOPPED) {
                Log.i(TAG, "VM is not running (status: ${vm?.status ?: "null"}), skipping stop")
                cleanup(VmState.Stopped)
                return@withContext
            }

            try {
                withContext(Dispatchers.IO) { vm.stop() }
            } catch (e: VirtualMachineException) {
                Log.w(TAG, "Failed to stop VM, forcing stopped state", e)
                cleanup(VmState.Stopped)
            }
        }

    suspend fun stop() =
        withContext(vmDispatcher) {
            if (_vmState.value == VmState.Stopped) return@withContext
            if (_vmState.value == VmState.Stopping) {
                waitForStop()
                return@withContext
            }

            initiateStop()
            waitForStop()
        }

    private suspend fun waitForStop() {
        _vmState.first { it != VmState.Stopping }
    }

    fun stopInBackground() {
        repositoryScope.launch { stop() }
    }

    internal fun handleVmStopped(vm: VirtualMachine, targetState: VmState) {
        if (vm == virtualMachine) {
            cleanup(targetState)
        }
    }

    internal fun handleVmError(vm: VirtualMachine?, message: String, exception: Exception? = null) {
        if (vm == virtualMachine) {
            val fileNotFound = exception?.let {
                var cause: Throwable? = exception
                while (cause != null && cause !is java.io.FileNotFoundException) {
                    cause = cause.cause
                }
                cause
            }
            if (fileNotFound != null) {
                Log.e(TAG, "VM launch failed with FileNotFoundException:", fileNotFound)
            }
            _vmState.value = exception?.let { VmState.Error(message, it) } ?: VmState.Error(message)
            // This eventually calls `ForwarderHost.shutdown`, which is a blocking jni call. We're
            // keeping it on the control thread until we see hangs/errors.
            _guestAgentController.value?.stop()
        }
    }

    private fun calculateSparseDiskSize(): Long {
        // Create a sparse file with 95% of the total size for storage ballooning.
        val statFs = StatFs(context.filesDir.absolutePath)
        val hostSize = statFs.totalBytes
        return roundUp(hostSize * GUEST_SPARSE_DISK_SIZE_PERCENTAGE / 100)
    }

    private fun truncateDiskIfNecessary(image: InstalledImage) {
        val curSize = image.getApparentSize()
        val physicalSize = image.getPhysicalSize()

        val expectedSize = calculateSparseDiskSize()
        Log.d(
            TAG,
            "rootfs apparent size=$curSize, physical size=$physicalSize, expectedSize=$expectedSize",
        )

        if (curSize != expectedSize) {
            try {
                image.truncate(expectedSize)
            } catch (e: IOException) {
                throw RuntimeException("Failed to truncate a disk", e)
            }
        }
    }

    private const val GUEST_SPARSE_DISK_SIZE_PERCENTAGE = 95

    private const val ACTION_USB_PERMISSION = "com.android.virtualization.terminal.USB_PERMISSION"

    private fun registerUsbPreferenceListener() {
        if (false) return // !Flags.terminalUsbSupport()
        val sharedPref =
            context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPreferenceChangeListener)
    }

    private fun unregisterUsbPreferenceListener() {
        if (false) return // !Flags.terminalUsbSupport()
        val sharedPref =
            context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        sharedPref.unregisterOnSharedPreferenceChangeListener(sharedPreferenceChangeListener)
    }

    private fun isUsbPassthroughEnabled(): Boolean {
        if (false) return false // !Flags.terminalUsbSupport()
        val sharedPref =
            context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        return sharedPref.getBoolean(SettingsViewModel.KEY_USB_PASSTHROUGH, false)
    }

    private fun attachAllUsbDevices(vm: VirtualMachine) {
        if (!isUsbPassthroughEnabled()) return
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val deviceList = usbManager.deviceList
        Log.i(TAG, "Scanning for USB devices... Found ${deviceList.size} devices")
        for (device in deviceList.values) {
            if (usbDenylist.isDenylisted(device)) {
                Log.i(TAG, "Skipping denylisted USB device: ${device.deviceName}")
                continue
            }
            if (!usbManager.hasPermission(device)) {
                Log.i(TAG, "Requesting permission for USB device: ${device.deviceName}")
                requestUsbPermission(usbManager, device)
            } else {
                openAndAttachDevice(vm, usbManager, device)
            }
        }
    }

    private fun requestUsbPermission(usbManager: UsbManager, device: UsbDevice) {
        repositoryScope.launch(Dispatchers.Main) {
            val permissionIntent =
                PendingIntent.getBroadcast(
                    context,
                    0,
                    Intent(ACTION_USB_PERMISSION).apply { setPackage(context.packageName) },
                    PendingIntent.FLAG_MUTABLE,
                )

            val filter = IntentFilter(ACTION_USB_PERMISSION)
            context.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (ACTION_USB_PERMISSION == intent.action) {
                            synchronized(this) {
                                val dev: UsbDevice? =
                                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                                if (
                                    intent.getBooleanExtra(
                                        UsbManager.EXTRA_PERMISSION_GRANTED,
                                        false,
                                    )
                                ) {
                                    dev?.let {
                                        virtualMachine?.let { vm ->
                                            repositoryScope.launch(Dispatchers.IO) {
                                                if (isUsbPassthroughEnabled()) {
                                                    openAndAttachDevice(vm, usbManager, it)
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Log.d(TAG, "Permission denied for device $dev")
                                }
                            }
                        }
                        context.unregisterReceiver(this)
                    }
                },
                filter,
                Context.RECEIVER_NOT_EXPORTED,
            )

            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun openAndAttachDevice(vm: VirtualMachine, usbManager: UsbManager, device: UsbDevice) {
        if (!isUsbPassthroughEnabled()) return
        synchronized(attachedUsbDevices) {
            if (attachedUsbDevices.contains(device)) {
                Log.i(TAG, "USB device already attached: ${device.deviceName}")
                return
            }
        }
        try {
            val connection = usbManager.openDevice(device)
            if (connection != null) {
                try {
                    Log.i(
                        TAG,
                        "Attaching USB device: ${device.deviceName} (VID=${device.vendorId}, PID=${device.productId})",
                    )
                    vm.attachUsbDevice(connection)
                    attachedUsbDevices.add(device)
                } finally {
                    connection.close()
                }
            } else {
                Log.e(
                    TAG,
                    "Failed to open USB device (Returned null connection): ${device.deviceName} " +
                        "(VID=${device.vendorId}, PID=${device.productId}, Class=${device.deviceClass})",
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception while attaching USB device ${device.deviceName}", e)
        }
    }

    private val usbReceiverLock = Any()
    private var usbHotplugReceiver: BroadcastReceiver? = null

    private fun registerUsbHotplugReceiver(vm: VirtualMachine) {
        if (!isUsbPassthroughEnabled()) return
        synchronized(usbReceiverLock) {
            if (usbHotplugReceiver != null) return
            val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
            val filter =
                IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }

            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val action = intent.action
                        val device: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        device?.let { dev ->
                            repositoryScope.launch(Dispatchers.IO) {
                                if (UsbManager.ACTION_USB_DEVICE_ATTACHED == action) {
                                    Log.i(
                                        TAG,
                                        "USB Device Attached: ${dev.deviceName} (VID=${dev.vendorId}, PID=${dev.productId})",
                                    )
                                    if (!isUsbPassthroughEnabled()) {
                                        return@launch
                                    }
                                    if (usbDenylist.isDenylisted(dev)) {
                                        Log.i(
                                            TAG,
                                            "Skipping denylisted USB device: ${dev.deviceName}",
                                        )
                                        return@launch
                                    }
                                    if (!usbManager.hasPermission(dev)) {
                                        Log.i(
                                            TAG,
                                            "Requesting permission for dynamically attached USB device: ${dev.deviceName}",
                                        )
                                        requestUsbPermission(usbManager, dev)
                                    } else {
                                        openAndAttachDevice(vm, usbManager, dev)
                                    }
                                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED == action) {
                                    Log.i(
                                        TAG,
                                        "USB Device Detached: ${dev.deviceName} (VID=${dev.vendorId}, PID=${dev.productId})",
                                    )
                                    try {
                                        vm.detachUsbDevice(dev)
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Failed to detach USB device", e)
                                    } finally {
                                        attachedUsbDevices.remove(dev)
                                    }
                                }
                            }
                        }
                    }
                }
            try {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                usbHotplugReceiver = receiver
                Log.i(TAG, "Dynamic USB hotplug broadcast receiver registered successfully.")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register USB hotplug receiver", e)
            }
        }
    }

    private fun unregisterUsbHotplugReceiver() {
        synchronized(usbReceiverLock) {
            usbHotplugReceiver?.let {
                try {
                    context.unregisterReceiver(it)
                    Log.i(TAG, "Dynamic USB hotplug broadcast receiver unregistered.")
                } catch (e: Exception) {
                    /* ignore */
                }
                usbHotplugReceiver = null
            }
        }
    }

    private fun onUsbPassthroughPreferenceChanged(enabled: Boolean) {
        if (false) return // !Flags.terminalUsbSupport()
        val vm = virtualMachine
        if (vm == null || vm.status != VirtualMachine.STATUS_RUNNING) return

        usbPreferenceJob?.cancel()
        usbPreferenceJob =
            repositoryScope.launch(Dispatchers.IO) {
                if (enabled) {
                    registerUsbHotplugReceiver(vm)
                    attachAllUsbDevices(vm)
                } else {
                    unregisterUsbHotplugReceiver()
                    val devices =
                        synchronized(attachedUsbDevices) {
                            val list = attachedUsbDevices.toList()
                            attachedUsbDevices.clear()
                            list
                        }
                    for (dev in devices) {
                        try {
                            Log.i(
                                TAG,
                                "Detaching USB device due to passthrough disabled: ${dev.deviceName}",
                            )
                            vm.detachUsbDevice(dev)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to detach USB device ${dev.deviceName}", e)
                        }
                    }
                }
            }
    }

    private fun updateVmStateToRunning(state: VmState.Running) {
        _vmState.value = state
        autoShareFolders()
    }

    fun autoShareFolders() {
        if (false) { // !Flags.selectiveHostFileSharing()
            return
        }
        val vm = virtualMachine ?: return
        if (_vmState.value !is VmState.Running) return
        repositoryScope.launch {
            try {
                val uris = SafUriResolver.getSharedFolders(context).toList()
                Log.i(TAG, "Auto-sharing folders on startup: $uris")
                for (uriStr in uris) {
                    val uri = android.net.Uri.parse(uriStr)
                    val path = SafUriResolver.resolveUriToPath(context, uri)
                    if (path != null) {
                        try {
                            vm.shareDirectory(path)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to auto-share folder (exception): $path", e)
                        }
                    } else {
                        Log.e(TAG, "Failed to resolve URI to path: $uriStr")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to auto-share folders on startup", e)
            }
        }
    }

    suspend fun shareDirectory(uri: android.net.Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (false) { // !Flags.selectiveHostFileSharing()
                return@withContext Result.failure(IllegalStateException("Feature flag disabled"))
            }
            val path =
                SafUriResolver.resolveUriToPath(context, uri)
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Failed to resolve URI to path")
                    )
            val vm = virtualMachine
            if (vm != null && _vmState.value is VmState.Running) {
                try {
                    vm.shareDirectory(path)
                } catch (e: Exception) {
                    return@withContext Result.failure(e)
                }
            }
            SafUriResolver.addSharedFolder(context, uri.toString())
            loadSharedFolders()
            Result.success(Unit)
        }

    suspend fun unshareDirectory(uri: android.net.Uri): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (false) { // !Flags.selectiveHostFileSharing()
                return@withContext Result.failure(IllegalStateException("Feature flag disabled"))
            }
            val path =
                SafUriResolver.resolveUriToPath(context, uri)
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Failed to resolve URI to path")
                    )
            val vm = virtualMachine
            if (vm != null && _vmState.value is VmState.Running) {
                try {
                    vm.unshareDirectory(path)
                } catch (e: Exception) {
                    return@withContext Result.failure(e)
                }
            }
            SafUriResolver.removeSharedFolder(context, uri.toString())
            loadSharedFolders()
            Result.success(Unit)
        }
}

private class VmCallback(private val context: Context, private val vmName: String) :
    VirtualMachineCallback {
    private val TAG = Constants.TAG

    override fun onPayloadStarted(vm: VirtualMachine) {}

    override fun onPayloadReady(vm: VirtualMachine) {}

    override fun onPayloadFinished(vm: VirtualMachine, exitCode: Int) {}

    override fun onError(vm: VirtualMachine, errorCode: Int, message: String) {
        if (vm != VmController.virtualMachine) return

        VmController.repositoryScope.launch {
            if (vm != VmController.virtualMachine) return@launch
            Log.e(TAG, "VM error: $message ($errorCode)")
            VmController.handleVmError(vm, "VM error: $message")
        }
    }

    override fun onStopped(vm: VirtualMachine, reason: Int) {
        if (vm != VmController.virtualMachine) return

        VmController.repositoryScope.launch {
            if (vm != VmController.virtualMachine) return@launch

            Log.i(TAG, "VM stopped. reason: $reason")
            val oomDetected =
                withContext(Dispatchers.IO) {
                    NoLogger.waitForPipingToFinish()
                    NoLogger.isOomDetected(context, vmName)
                }

            if (vm != VmController.virtualMachine) {
                Log.d(TAG, "Ignoring onStopped for old VM instance after logging sync")
                return@launch
            }

            val isExpectedStop =
                VmController.vmState.value == VmState.Stopping ||
                    VmController.vmState.value == VmState.Stopped
            val targetState =
                if (
                    reason == VirtualMachineCallback.STOP_REASON_SHUTDOWN ||
                        (reason == VirtualMachineCallback.STOP_REASON_KILLED && isExpectedStop)
                ) {
                    VmState.Stopped
                } else if (reason == VirtualMachineCallback.STOP_REASON_REBOOT) {
                    if (oomDetected) {
                        VmController.OomException()
                        VmState.Error(VmController.OomException())
                    } else {
                        VmState.Rebooting
                    }
                } else {
                    Log.e(TAG, "VM stopped unexpectedly. reason: $reason")
                    if (oomDetected) {
                        VmState.Error(VmController.OomException())
                    } else {
                        VmState.Error("VM stopped unexpectedly: $reason")
                    }
                }
            VmController.handleVmStopped(vm, targetState)
        }
    }

    override fun onGuestAgentRegistered(vm: VirtualMachine, port: Int) {
        if (vm != VmController.virtualMachine) return

        VmController.repositoryScope.launch {
            if (VmController.isStoppingOrStopped(vm)) return@launch

            Log.d(TAG, "Guest agent registered on port $port. Imply AIDL connection")

            val result =
                runCatching {
                        // `connectToVsockServer` may block, but we're keeping it on the control
                        // thread until we see hangs/errors.
                        val guestAgentBinder = vm.connectToVsockServer(port.toLong())
                        val guestAgent = IGuestAgent.Stub.asInterface(guestAgentBinder)
                        val binder = guestAgent.getAgentExtension(IDebianService.DESCRIPTOR)
                        if (binder == null) {
                            throw RuntimeException("getAgentExtension() shouldn't return null")
                        }
                        val debianService = IDebianService.Stub.asInterface(binder)
                        val binderKoi = guestAgent.getAgentExtension(IkoiService.DESCRIPTOR)
                        val ikoiService = binderKoi?.let { IkoiService.Stub.asInterface(it) }
                        Triple(guestAgent, debianService, ikoiService)
                    }
                    .onFailure { e -> Log.w(TAG, "Failed to setup guest agent connection", e) }

            val exception = result.exceptionOrNull()
            if (exception != null) {
                VmController.handleVmError(
                    vm,
                    "Failed to connect to guest agent",
                    exception as? Exception,
                )
                return@launch
            }

            val (guestAgent, debianService, ikoiService) = result.getOrThrow()
            VmController._guestAgentController.value?.start(vm, guestAgent, debianService, ikoiService)

            val sharedPref =
                context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
            if (SettingsViewModel.shareTimePref(sharedPref)) {
                VmController._guestAgentController.value?.setTime()
            }
            sharedPref.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { sharedPref, key ->
                    if (key == SettingsViewModel.KEY_SHARE_TIME && SettingsViewModel.shareTimePref(sharedPref)) {
                        VmController._guestAgentController.value?.setTime()
                    }
                }
            )

            Log.d(TAG, "Guest agent ready")
        }
    }
}
