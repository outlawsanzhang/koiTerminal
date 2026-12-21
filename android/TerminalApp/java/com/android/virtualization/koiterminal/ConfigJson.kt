/*
 * Copyright (C) 2024 The Android Open Source Project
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

import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineCustomImageConfig
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import java.io.Reader
import java.lang.Exception
import java.lang.NoSuchMethodError
import java.lang.RuntimeException
import java.nio.file.Path

/** This class and its inner classes model vm_config.json. */
internal data class ConfigJson(
    @SerializedName("protected") private val isProtected: Boolean = false,
    private val name: String?,
    private val cpu_topology: String? = "one_cpu",
    private val platform_version: String?,
    private val memory_mib: Int? = null,
    private val hugepages: Boolean = false,
    private val console_input_device: String?,
    private val bootloader: String?,
    private val pflash: Array<String>?,
    private val kernel: String?,
    private val initrd: String?,
    internal val params: String?,
    private val debuggable: Boolean = false,
    private val console_out: Boolean = false,
    private val connect_console: Boolean = false,
    private val network: Boolean = false,
    private val input: InputJson?,
    private val audio: AudioJson?,
    private val disks: Array<DiskJson>?,
    private val sharedPath: Array<SharedPathJson>?,
    private val display: DisplayJson?,
    private val gpu: GpuJson?,
    private val auto_memory_balloon: Boolean = false,
    private val boot_timeout_secs: Int?,
    private val smbios: SmbiosJson?,
    val use_virtio_console: Boolean? = null,
    private val usb_config: UsbConfigJson?,
) {
    private fun getCpuTopology(): Int {
        return when (cpu_topology) {
            "one_cpu",
            null -> VirtualMachineConfig.CPU_TOPOLOGY_ONE_CPU
            "match_host" -> VirtualMachineConfig.CPU_TOPOLOGY_MATCH_HOST
            else -> throw RuntimeException("invalid cpu topology: $cpu_topology")
        }
    }

    private fun getDebugLevel(): Int {
        return if (debuggable) VirtualMachineConfig.DEBUG_LEVEL_FULL
        else VirtualMachineConfig.DEBUG_LEVEL_NONE
    }

    internal fun getBootTimeoutSecs(): Int {
        return boot_timeout_secs ?: DEFAULT_BOOT_TIMEOUT_SECS
    }

    fun disableHugepages(): ConfigJson {
        return this.copy(hugepages = false)
    }

    fun setSharedPaths(paths: Array<String>): ConfigJson {
        return this.copy(sharedPath = paths.map { SharedPathJson(it) }.toTypedArray())
    }

    fun getMemoryMiB(): Int {
        return memory_mib ?: 0
    }

    internal fun getConsoleInputDevice(): String? {
        return console_input_device
    }

    /** Converts this parsed JSON into VirtualMachineConfig Builder */
    fun toConfigBuilder(context: Context): VirtualMachineConfig.Builder {
        Log.i("ConfigJson.toConfigBuilder", "this = ${this.toString()}")
        return VirtualMachineConfig.Builder(context)
            .setProtectedVm(isProtected)
            .setMemoryBytesFromMiB(memory_mib)
            .setShouldUseHugepages(hugepages)
            .setConsoleInputDevice(console_input_device)
            .setCpuTopology(getCpuTopology())
            .setCustomImageConfig(toCustomImageConfigBuilder(context).build())
            .setDebugLevel(getDebugLevel())
            .setVmOutputCaptured(console_out)
            .setConnectVmConsole(connect_console)
    }

    fun toCustomImageConfigBuilder(
        context: Context,
        waylandBridgeEnabled: Boolean = false,
    ): VirtualMachineCustomImageConfig.Builder {
        val builder = VirtualMachineCustomImageConfig.Builder()

        builder
            .setName(name)
            .setOsName("debian")
            .setBootloaderPath(bootloader)
            .setKernelPath(kernel)
            .setInitrdPath(initrd)
            .setPflashPaths(pflash)
            .useNetwork(network)
            .useAutoMemoryBalloon(auto_memory_balloon)

        if (input != null) {
            builder
                .useTouch(input.touchscreen)
                .useKeyboard(input.keyboard)
                .useMouse(input.mouse)
                .useTrackpad(input.trackpad)
                .useSwitches(input.switches)
        }

        if (audio != null) {
            builder.setAudioConfig(audio.toConfig())
        }

        if (display != null) {
            builder.setDisplayConfig(display.toConfig(context))
        }

        if (gpu != null) {
            builder.setGpuConfig(gpu.toConfig(context, waylandBridgeEnabled))
        }

        if (usb_config != null) { // Flags.terminalUsbSupport() && 
            builder.setUsbConfig(usb_config.toConfig())
        }

        if (hugepages) {
            builder.addParam("transparent_hugepage=always")
        }

        params?.split(" ".toRegex())?.filter { it.isNotEmpty() }?.forEach { builder.addParam(it) }

        disks?.forEach { builder.addDisk(it.toConfig()) }

        sharedPath?.mapNotNull { it.toConfig(context) }?.forEach { builder.addSharedPath(it) }

        smbios?.let {
            builder.setSmbiosOptions(
                VirtualMachineCustomImageConfig.SmbiosOptions(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    it.oem_strings,
                )
            )
        }

        return builder
    }

    internal data class SharedPathJson(private val sharedPath: String?) {
        fun toConfig(context: Context): VirtualMachineCustomImageConfig.SharedPath? {
            try {
                val terminalUid = getTerminalUid(context)
                if (sharedPath == null) return null
                // At least this is what Google currently recommends:
                // https://developer.android.com/privacy-and-security/risks/path-traversal
                val canonPath = File(sharedPath).canonicalPath
                if (canonPath == STORAGE_ROOT || canonPath?.startsWith(STORAGE_ROOT + "/") == true) {
                    if (Environment.isExternalStorageManager()) {
                        val currentUserId = context.userId
                        val path = "$STORAGE_ROOT/$currentUserId" + canonPath.removePrefix(STORAGE_ROOT)
                        return VirtualMachineCustomImageConfig.SharedPath(
                            path,
                            terminalUid,
                            terminalUid,
                            GUEST_UID,
                            GUEST_GID,
                            7,
                            "android",
                            "android",
                            "",
                        )
                    }
                }
                return null
            } catch (e: PackageManager.NameNotFoundException) {
                return null
            } catch (e: NoSuchMethodError) {
                return null
            }
        }

        @Throws(PackageManager.NameNotFoundException::class)
        fun getTerminalUid(context: Context): Int {
            return context
                .getPackageManager()
                .getPackageUidAsUser(context.getPackageName(), context.userId)
        }

        companion object {
            private const val GUEST_UID = 1000
            private const val GUEST_GID = 100
            private const val STORAGE_ROOT = "/storage/emulated"
        }
    }

    internal data class InputJson(
        val touchscreen: Boolean = false,
        val keyboard: Boolean = false,
        val mouse: Boolean = false,
        val switches: Boolean = false,
        val trackpad: Boolean = false,
    )

    internal data class AudioJson(private val microphone: Boolean?, private val speaker: Boolean?) {

        fun toConfig(): VirtualMachineCustomImageConfig.AudioConfig {
            val builder = VirtualMachineCustomImageConfig.AudioConfig.Builder()
            microphone?.let { builder.setUseMicrophone(it) }
            speaker?.let { builder.setUseSpeaker(it) }
            return builder.build()
        }
    }

    internal data class DiskJson(
        private val writable: Boolean = false,
        private val image: String?,
        private val partitions: Array<PartitionJson>?,
    ) {
        fun toConfig(): VirtualMachineCustomImageConfig.Disk {
            val d =
                if (writable) VirtualMachineCustomImageConfig.Disk.RWDisk(image)
                else VirtualMachineCustomImageConfig.Disk.RODisk(image)
            partitions?.forEach {
                val writable = this.writable && it.writable
                d.addPartition(
                    VirtualMachineCustomImageConfig.Partition(it.label, it.path, writable, it.guid)
                )
            }
            return d
        }
    }

    internal data class PartitionJson(
        val writable: Boolean = false,
        val label: String?,
        val path: String?,
        val guid: String?,
    )

    internal data class DisplayJson(
        private val scale: Float = 0f,
        private val refresh_rate: Int = 0,
        private val width_pixels: Int = 0,
        private val height_pixels: Int = 0,
    ) {
        fun toConfig(context: Context): VirtualMachineCustomImageConfig.DisplayConfig {
            val wm = context.getSystemService<WindowManager>(WindowManager::class.java)
            val metrics = wm.currentWindowMetrics
            val dispBounds = metrics.bounds

            val width = if (width_pixels > 0) width_pixels else dispBounds.right
            val height = if (height_pixels > 0) height_pixels else dispBounds.bottom

            var dpi = (DisplayMetrics.DENSITY_DEFAULT * metrics.density).toInt()
            if (scale > 0.0f) {
                dpi = (dpi * scale).toInt()
            }

            var refreshRate = context.display.refreshRate.toInt()
            if (this.refresh_rate != 0) {
                refreshRate = this.refresh_rate
            }

            return VirtualMachineCustomImageConfig.DisplayConfig.Builder()
                .setWidth(width)
                .setHeight(height)
                .setHorizontalDpi(dpi)
                .setVerticalDpi(dpi)
                .setRefreshRate(refreshRate)
                .build()
        }
    }

    internal data class GpuJson(
        private val pci_address: String?,
        private val renderer_features: String?,
        private val renderer_use_egl: Boolean?,
        private val context_types: Array<String>?,
    ) {
        fun toConfig(
            context: Context,
            waylandBridgeEnabled: Boolean = false,
        ): VirtualMachineCustomImageConfig.GpuConfig {
            val builder = VirtualMachineCustomImageConfig.GpuConfig.Builder()
            builder.setPciAddress(pci_address)
            builder.setRendererFeatures(renderer_features)
            renderer_use_egl?.let { builder.setRendererUseEgl(it) }
            builder.setContextTypes(context_types)

            val pfd = Application.getWaylandSocketFileOPathFd(context)
            if (pfd != null && waylandBridgeEnabled) {
                builder.setWaylandSocketFd(pfd)
            }

            return builder.build()
        }
    }

    internal data class SmbiosJson(val oem_strings: Array<String>?)

    internal data class UsbConfigJson(
        private val controller: Boolean = false,
        private val devices: Array<String>?,
    ) {
        fun toConfig(): VirtualMachineCustomImageConfig.UsbConfig {
            return VirtualMachineCustomImageConfig.UsbConfig.Builder()
                .setController(controller)
                .setDevices(devices)
                .build()
        }
    }

    companion object {
        private const val DEBUG = true
        const val DEFAULT_BOOT_TIMEOUT_SECS: Int = 60
        const val DEFAULT_MEMORY_MIB: Int = 1024
        const val DEFAULT_CONSOLE_INPUT_DEVICE: String = "hvc0"

        /** Parses JSON file at jsonPath */
        fun from(context: Context, jsonPath: Path): ConfigJson {
            Log.i("VmTerminalApp", "Parsing VM config at $jsonPath")
            try {
                FileReader(jsonPath.toFile()).use { fileReader ->
                    val content = replaceKeywords(fileReader, context)
                    return Gson().fromJson(content, ConfigJson::class.java)
                }
            } catch (e: Exception) {
                throw RuntimeException("Failed to parse $jsonPath", e)
            }
        }

        @Throws(IOException::class)
        private fun replaceKeywords(r: Reader, context: Context): String {
            val rules: Map<String, String> =
                mapOf(
                    "\\\$PAYLOAD_DIR" to InstalledImage.getDefault(context).installDir.toString(),
                    "\\\$PACKAGE_NAME" to context.getPackageName(),
                    "\\\$APP_DATA_DIR" to context.getDataDir().toString(),
                    "[\"']console_in[\"']" to "\"use_virtio_console\"", // old koiTerminal name for use_virtio_console
                )

            return BufferedReader(r).useLines { lines ->
                lines
                    .map { line ->
                        rules.entries.fold(line) { acc, rule ->
                            acc.replace(rule.key.toRegex(), rule.value)
                        }
                    }
                    .joinToString("\n")
            }
        }
    }
}

private fun VirtualMachineConfig.Builder.setMemoryBytesFromMiB(
    memoryMib: Int?
): VirtualMachineConfig.Builder {
    val mib = memoryMib ?: ConfigJson.DEFAULT_MEMORY_MIB
    return this.setMemoryBytes(mib.toLong() * 1024 * 1024)
}
