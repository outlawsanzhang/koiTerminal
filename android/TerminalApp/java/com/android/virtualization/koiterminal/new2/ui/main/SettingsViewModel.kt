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
package com.android.virtualization.koiterminal.new2.ui.main

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.android.virtualization.koiterminal.GraphicsManager
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.Installer
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.core.VmUriHandler
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DisplayResolution(val scale: Float) {
    FULL(1.0f),
    HALF(0.5f),
    QUARTER(0.25f),
}

enum class NetworkConnection() {
    NONE,
    FULL,
    MANAGED_SOCKS5,
    DELEGATE_SOCKS5,
}

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val sharedPref = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val defaultResolution =
        application.resources.getString(R.string.default_display_resolution)

    private val _currentMemoryMb =
        MutableStateFlow(sharedPref.getInt(KEY_MEMORY_MIB, calculateDefaultMemoryMiB(application)))
    val currentMemoryMb: StateFlow<Int> = _currentMemoryMb.asStateFlow()

    private val _displayResolution =
        MutableStateFlow(sharedPref.getString(KEY_DISPLAY_RESOLUTION, defaultResolution)!!)
    val displayResolution: StateFlow<DisplayResolution> =
        _displayResolution
            .map { DisplayResolution.valueOf(it) }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(),
                DisplayResolution.valueOf(defaultResolution),
            )

    private val _keepAwakeMinutes = MutableStateFlow(sharedPref.getInt(KEY_KEEP_AWAKE, 0))
    val keepAwakeMinutes: StateFlow<Int> = _keepAwakeMinutes.asStateFlow()

    private val _consoleType =
        MutableStateFlow(sharedPref.getString(KEY_CONSOLE_TYPE, DEFAULT_CONSOLE_TYPE)!!)
    val consoleType: StateFlow<String> = _consoleType.asStateFlow()

    private val _fontSize = MutableStateFlow(sharedPref.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE))
    val fontSize: StateFlow<Int> = _fontSize.asStateFlow()

    private val _isManualZoom = MutableStateFlow(sharedPref.getBoolean(KEY_IS_MANUAL_ZOOM, false))
    val isManualZoom: StateFlow<Boolean> = _isManualZoom.asStateFlow()

    private val _autoForwardAllPorts =
        MutableStateFlow(sharedPref.getBoolean(KEY_AUTO_FORWARD_ALL_PORTS, false))
    val autoForwardAllPorts: StateFlow<Boolean> = _autoForwardAllPorts.asStateFlow()

    private val vmUriHandler = VmUriHandler.getInstance(application)
    val autoForwardUrls: StateFlow<Boolean> = vmUriHandler.autoForwardUrls
    val urlForwarderPrompted: StateFlow<Boolean> = vmUriHandler.urlForwarderPrompted

    private val _waylandBridgeEnabled =
        MutableStateFlow(sharedPref.getBoolean(KEY_WAYLAND_BRIDGE, false))
    val waylandBridgeEnabled: StateFlow<Boolean> = _waylandBridgeEnabled.asStateFlow()

    private val _userspaceNetworkEnabled =
        MutableStateFlow(sharedPref.getBoolean(KEY_USERSPACE_NETWORK, false))
    val userspaceNetworkEnabled: StateFlow<Boolean> = _userspaceNetworkEnabled.asStateFlow()

    private val _usbPassthroughEnabled =
        MutableStateFlow(sharedPref.getBoolean(KEY_USB_PASSTHROUGH, false))
    val usbPassthroughEnabled: StateFlow<Boolean> = _usbPassthroughEnabled.asStateFlow()

    private val _graphicsAccelerationType = MutableStateFlow(VmController.graphicsAccelerationType)
    val graphicsAccelerationType: StateFlow<GraphicsManager.AccelerationType> =
        _graphicsAccelerationType.asStateFlow()

    private val _fontFamily =
        MutableStateFlow(sharedPref.getString(KEY_FONT_FAMILY, DEFAULT_FONT_FAMILY)!!)
    val fontFamily: StateFlow<String> = _fontFamily.asStateFlow()

    private val _importedFonts = MutableStateFlow<List<String>>(emptyList())
    val importedFonts: StateFlow<List<String>> = _importedFonts.asStateFlow()

    private val _errorEvent = MutableSharedFlow<String>()
    val errorEvent: SharedFlow<String> = _errorEvent.asSharedFlow()

    private val _networkConnection = MutableStateFlow(networkConnectionPref(sharedPref).name)
    val networkConnection: StateFlow<NetworkConnection> =
        _networkConnection
            .map { NetworkConnection.valueOf(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), NetworkConnection.FULL)
    private val _socks5Delegate = MutableStateFlow(socks5DelegatePref(sharedPref))
    val socks5Delegate: StateFlow<Int> = _socks5Delegate.asStateFlow()
    private val _socks5LoopbackOk = MutableStateFlow(socks5LoopbackOkPref(sharedPref))
    val socks5LoopbackOk: StateFlow<Boolean> = _socks5LoopbackOk.asStateFlow()
    private val _shareTime = MutableStateFlow(shareTimePref(sharedPref))
    val shareTime: StateFlow<Boolean> = _shareTime.asStateFlow()

    private val sharedPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_MEMORY_MIB -> {
                _currentMemoryMb.value =
                    sharedPref.getInt(KEY_MEMORY_MIB, calculateDefaultMemoryMiB(application))
            }
            KEY_DISPLAY_RESOLUTION -> {
                _displayResolution.value =
                    sharedPref.getString(KEY_DISPLAY_RESOLUTION, defaultResolution)!!
            }
            KEY_KEEP_AWAKE -> {
                _keepAwakeMinutes.value = sharedPref.getInt(KEY_KEEP_AWAKE, 0)
            }
            KEY_CONSOLE_TYPE -> {
                _consoleType.value = sharedPref.getString(KEY_CONSOLE_TYPE, DEFAULT_CONSOLE_TYPE)!!
            }
            KEY_FONT_SIZE -> {
                _fontSize.value = sharedPref.getInt(KEY_FONT_SIZE, DEFAULT_FONT_SIZE)
            }
            KEY_IS_MANUAL_ZOOM -> {
                _isManualZoom.value = sharedPref.getBoolean(KEY_IS_MANUAL_ZOOM, false)
            }
            KEY_AUTO_FORWARD_ALL_PORTS -> {
                _autoForwardAllPorts.value =
                    sharedPref.getBoolean(KEY_AUTO_FORWARD_ALL_PORTS, false)
            }
            KEY_WAYLAND_BRIDGE -> {
                _waylandBridgeEnabled.value = sharedPref.getBoolean(KEY_WAYLAND_BRIDGE, false)
            }
            KEY_USERSPACE_NETWORK -> {
                _userspaceNetworkEnabled.value = sharedPref.getBoolean(KEY_USERSPACE_NETWORK, false)
            }
            KEY_USB_PASSTHROUGH -> {
                _usbPassthroughEnabled.value = sharedPref.getBoolean(KEY_USB_PASSTHROUGH, false)
            }
            KEY_FONT_FAMILY -> {
                _fontFamily.value = sharedPref.getString(KEY_FONT_FAMILY, DEFAULT_FONT_FAMILY)!!
            }
            KEY_NETWORK_CONNECTION -> {
                _networkConnection.value = networkConnectionPref(sharedPref).name
            }
            KEY_SOCKS5_DELEGATE -> {
                _socks5Delegate.value = socks5DelegatePref(sharedPref)
            }
            KEY_SOCKS5_LOOPBACK_OK -> {
                _socks5LoopbackOk.value = socks5LoopbackOkPref(sharedPref)
            }
            KEY_SHARE_TIME -> {
                _shareTime.value = shareTimePref(sharedPref)
            }
        }
    }

    init {
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)
        loadImportedFonts()
    }

    private fun loadImportedFonts() {
        viewModelScope.launch(Dispatchers.IO) {
            val fontsDir = File(getApplication<Application>().filesDir, "fonts")
            if (fontsDir.exists()) {
                val fonts =
                    fontsDir.listFiles()?.map { it.name.substringBeforeLast(".") }?.sorted()
                        ?: emptyList()
                _importedFonts.value = fonts
            }
        }
    }

    val maxMemoryMb: Int = calculateMaxMemoryMb(application)

    private val _showRebootDialog = MutableStateFlow(false)
    val showRebootDialog: StateFlow<Boolean> = _showRebootDialog.asStateFlow()

    private val _showKeepAwakeDialog = MutableStateFlow(false)
    val showKeepAwakeDialog: StateFlow<Boolean> = _showKeepAwakeDialog.asStateFlow()

    private val _showMemoryDialog = MutableStateFlow(false)
    val showMemoryDialog: StateFlow<Boolean> = _showMemoryDialog.asStateFlow()

    private val _showConsoleTypeDialog = MutableStateFlow(false)
    val showConsoleTypeDialog: StateFlow<Boolean> = _showConsoleTypeDialog.asStateFlow()

    fun setMemoryMb(mb: Int) {
        if (mb != _currentMemoryMb.value) {
            sharedPref.edit().putInt(KEY_MEMORY_MIB, mb).apply()
            _currentMemoryMb.value = mb
            _showRebootDialog.value = true
        }
    }

    fun setDisplayResolution(resolution: DisplayResolution) {
        if (resolution.name != _displayResolution.value) {
            sharedPref.edit().putString(KEY_DISPLAY_RESOLUTION, resolution.name).apply()
            _displayResolution.value = resolution.name
        }
    }

    fun setKeepAwakeMinutes(minutes: Int) {
        if (minutes != _keepAwakeMinutes.value) {
            sharedPref.edit().putInt(KEY_KEEP_AWAKE, minutes).apply()
            _keepAwakeMinutes.value = minutes
        }
    }

    fun setConsoleType(type: String) {
        if (type != _consoleType.value) {
            sharedPref.edit().putString(KEY_CONSOLE_TYPE, type).apply()
            _consoleType.value = type
            _showRebootDialog.value = true
        }
    }

    fun setFontSize(size: Int) {
        setFontSize(size, isManual = true)
    }

    fun setFontSize(size: Int, isManual: Boolean) {
        val coerced = size.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE)
        if (coerced != _fontSize.value || isManual != _isManualZoom.value) {
            sharedPref
                .edit()
                .putInt(KEY_FONT_SIZE, coerced)
                .putBoolean(KEY_IS_MANUAL_ZOOM, isManual)
                .apply()
            _fontSize.value = coerced
            _isManualZoom.value = isManual
        }
    }

    fun resetFontSize() {
        setFontSize(DEFAULT_FONT_SIZE, isManual = false)
    }

    fun setAutoForwardAllPorts(enabled: Boolean) {
        if (enabled != _autoForwardAllPorts.value) {
            sharedPref.edit().putBoolean(KEY_AUTO_FORWARD_ALL_PORTS, enabled).apply()
            _autoForwardAllPorts.value = enabled
        }
    }

    fun setUrlForwardingPreference(enabled: Boolean) {
        vmUriHandler.setUrlForwardingPreference(enabled)
    }

    fun setWaylandBridgeEnabled(enabled: Boolean) {
        Log.i("VmTerminalApp", "setWaylandBridgeEnabled: $enabled")
        if (enabled != _waylandBridgeEnabled.value) {
            sharedPref.edit().putBoolean(KEY_WAYLAND_BRIDGE, enabled).apply()
            _waylandBridgeEnabled.value = enabled
            Log.i("VmTerminalApp", "Setting showRebootDialog to true")
            _showRebootDialog.value = true
        }
    }

    fun setUserspaceNetworkEnabled(enabled: Boolean) {
        if (enabled != _userspaceNetworkEnabled.value) {
            sharedPref.edit().putBoolean(KEY_USERSPACE_NETWORK, enabled).apply()
            _userspaceNetworkEnabled.value = enabled
            _showRebootDialog.value = true
        }
    }

    fun setUsbPassthroughEnabled(enabled: Boolean) {
        if (enabled != _usbPassthroughEnabled.value) {
            sharedPref.edit().putBoolean(KEY_USB_PASSTHROUGH, enabled).apply()
            _usbPassthroughEnabled.value = enabled
        }
    }

    fun setGraphicsAccelerationType(type: GraphicsManager.AccelerationType) {
        if (type != VmController.graphicsAccelerationType) {
            VmController.setGraphicsAccelerationType(type)
            _graphicsAccelerationType.value = type
            // TODO(b/539486562): Remove auto-disable when 2D+cross-domain support is fixed.
            if (type == GraphicsManager.AccelerationType.Lavapipe) {
                setWaylandBridgeEnabled(false)
            }
            _showRebootDialog.value = true
        }
    }

    fun setNetworkConnection(connection: NetworkConnection) {
        if (connection.name != _networkConnection.value) {
            sharedPref.edit().putString(KEY_NETWORK_CONNECTION, connection.name).apply()
            _networkConnection.value = connection.name
        }
    }

    fun setSocks5Delegate(port: Int) {
        if (port != _socks5Delegate.value && port > 0 && port <= 65535) {
            sharedPref.edit().putInt(KEY_SOCKS5_DELEGATE, port).apply()
            _socks5Delegate.value = port
        }
    }

    fun setSocks5LoopbackOk(ok: Boolean) {
        if (ok != _socks5LoopbackOk.value) {
            sharedPref.edit().putBoolean(KEY_SOCKS5_LOOPBACK_OK, ok).apply()
            _socks5LoopbackOk.value = ok
        }
    }

    fun setShareTime(share: Boolean) {
        if (share != _shareTime.value) {
            sharedPref.edit().putBoolean(KEY_SHARE_TIME, share).apply()
            _shareTime.value = share
        }
    }

    fun setShowKeepAwakeDialog(show: Boolean) {
        _showKeepAwakeDialog.value = show
    }

    fun setShowMemoryDialog(show: Boolean) {
        _showMemoryDialog.value = show
    }

    fun setShowConsoleTypeDialog(show: Boolean) {
        _showConsoleTypeDialog.value = show
    }

    fun dismissRebootDialog() {
        _showRebootDialog.value = false
    }

    override fun onCleared() {
        super.onCleared()
        sharedPref.unregisterOnSharedPreferenceChangeListener(sharedPrefListener)
    }

    private fun calculateMaxMemoryMb(context: Context): Int {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        // Set maximum to 70% of total system RAM
        return (memoryInfo.totalMem / (1024 * 1024) * 0.7).toInt()
    }

    // Recovery related operations moved from RecoveryPage
    fun resetTerminal(backup: Boolean) {
        viewModelScope.launch {
            Installer.prepareForUninstall()
            VmController.stop()
            Installer.uninstall(backup)
        }
    }

    suspend fun deleteBackup(): Boolean {
        return Installer.deleteBackup()
    }

    fun hasBackup(): Boolean {
        return Installer.hasBackup()
    }

    fun setFontFamily(font: String) {
        if (font != _fontFamily.value) {
            sharedPref.edit().putString(KEY_FONT_FAMILY, font).apply()
            _fontFamily.value = font
        }
    }

    fun importFont(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val contentResolver = getApplication<Application>().contentResolver
                var fileName = "custom_font.ttf"
                var fileSize: Long = 0
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        Log.w("SettingsViewModel", "Empty cursor for Uri: $uri")
                        _errorEvent.emit("Failed to import font: Empty file metadata")
                        return@launch
                    }
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex == -1 || sizeIndex == -1) {
                        Log.w("SettingsViewModel", "Required columns missing for Uri: $uri")
                        _errorEvent.emit("Failed to import font: Missing file metadata")
                        return@launch
                    }
                    fileName = cursor.getString(nameIndex)
                    fileSize = cursor.getLong(sizeIndex)
                }
                    ?: run {
                        Log.w("SettingsViewModel", "Failed to query Uri: $uri (cursor is null)")
                        _errorEvent.emit("Failed to import font: Invalid file Uri")
                        return@launch
                    }

                if (fileSize > MAX_FONT_FILE_SIZE_BYTES) {
                    Log.w("SettingsViewModel", "Font file too large: $fileSize bytes")
                    _errorEvent.emit("Font file size exceeds 15MB limit")
                    return@launch
                }

                val fontsDir = File(getApplication<Application>().filesDir, "fonts")
                if (!fontsDir.exists()) {
                    fontsDir.mkdirs()
                }
                val destFile = File(fontsDir, fileName)

                contentResolver.openInputStream(uri)?.use { input ->
                    destFile.outputStream().use { output -> input.copyTo(output) }
                }

                val fontFamilyName = fileName.substringBeforeLast(".")
                loadImportedFonts()
                Log.d(
                    "SettingsViewModel",
                    "Successfully imported font: $fontFamilyName to ${destFile.absolutePath}",
                )
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Failed to import font", e)
            }
        }
    }

    fun deleteFont(fontFamilyName: String) {
        viewModelScope.launch {
            try {
                val file = getFontFile(fontFamilyName)
                if (file != null && file.exists()) {
                    withContext(Dispatchers.IO) { file.delete() }
                    Log.d("SettingsViewModel", "Deleted font file: ${file.absolutePath}")
                }
                if (_fontFamily.value.equals(fontFamilyName, ignoreCase = true)) {
                    setFontFamily(DEFAULT_FONT_FAMILY)
                }
                loadImportedFonts()
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Failed to delete font", e)
            }
        }
    }

    suspend fun getFontFile(fontFamilyName: String): File? =
        withContext(Dispatchers.IO) {
            val fontsDir = File(getApplication<Application>().filesDir, "fonts")
            if (!fontsDir.exists()) return@withContext null
            fontsDir.listFiles()?.firstOrNull {
                it.name.substringBeforeLast(".").equals(fontFamilyName, ignoreCase = true)
            }
        }

    data class PreviewFontState(val name: String, val typeface: Typeface? = null)

    private val _previewFontState = MutableStateFlow(PreviewFontState(DEFAULT_FONT_FAMILY))
    val previewFontState: StateFlow<PreviewFontState> = _previewFontState.asStateFlow()

    private var previewJob: Job? = null

    fun updatePreviewFont(fontFamilyName: String) {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            if (fontFamilyName == DEFAULT_FONT_FAMILY) {
                _previewFontState.value = PreviewFontState(DEFAULT_FONT_FAMILY)
                return@launch
            }
            val file = getFontFile(fontFamilyName)
            if (file != null && file.exists()) {
                try {
                    val typeface = withContext(Dispatchers.IO) { Typeface.createFromFile(file) }
                    _previewFontState.value = PreviewFontState(fontFamilyName, typeface)
                } catch (e: Exception) {
                    Log.e("SettingsViewModel", "Failed to create Typeface from file", e)
                    _previewFontState.value = PreviewFontState(fontFamilyName, null)
                }
            } else {
                _previewFontState.value = PreviewFontState(fontFamilyName, null)
            }
        }
    }

    // TODO: Consider serving font files dynamically (e.g. via WebViewAssetLoader)
    // instead of converting them to Base64 strings and injecting them via Javascript.
    suspend fun getLocalFontBase64(fontFamilyName: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val file = getFontFile(fontFamilyName) ?: return@withContext null

            val extension = file.extension.lowercase()
            val format =
                when (extension) {
                    "ttf" -> "truetype"
                    "otf" -> "opentype"
                    "woff" -> "woff"
                    "woff2" -> "woff2"
                    else -> {
                        Log.w(
                            "SettingsViewModel",
                            "Unknown font extension: $extension, falling back to truetype",
                        )
                        "truetype"
                    }
                }

            try {
                val bytes = file.readBytes()
                val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                Pair(base64, format)
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Failed to read local font file", e)
                null
            }
        }

    companion object {
        internal const val PREFS_NAME = "terminal_settings"
        internal const val KEY_MEMORY_MIB = "memory_mib"
        internal const val KEY_DISPLAY_RESOLUTION = "display_resolution"
        internal const val KEY_KEEP_AWAKE = "keep_awake"
        internal const val KEY_CONSOLE_TYPE = "console_type"
        internal const val KEY_FONT_SIZE = "font_size"
        internal const val KEY_IS_MANUAL_ZOOM = "is_manual_zoom"
        internal const val KEY_AUTO_FORWARD_ALL_PORTS = "auto_forward_all_ports"
        internal const val KEY_AUTO_FORWARD_URLS = VmUriHandler.KEY_AUTO_FORWARD_URLS
        internal const val KEY_URL_FORWARDER_PROMPTED = VmUriHandler.KEY_URL_FORWARDER_PROMPTED
        internal const val KEY_WAYLAND_BRIDGE = "wayland_bridge"
        internal const val KEY_USERSPACE_NETWORK = "userspace_network"
        internal const val KEY_USB_PASSTHROUGH = "usb_passthrough"
        internal const val KEY_FONT_FAMILY = "font_family"
        internal const val KEY_NETWORK_CONNECTION = "network_connection"
        internal const val KEY_SOCKS5_DELEGATE = "socks5_delegate"
        internal const val KEY_SOCKS5_LOOPBACK_OK = "socks5_loopback_ok"
        internal const val KEY_SHARE_TIME = "share_time"
        // Ensure that guest is bootable, 1G should be reasonable
        const val MIN_MEMORY_MIB = 1024
        const val DEFAULT_CONSOLE_TYPE = "ttyd"
        const val CONSOLE_TYPE_VIRTIO_CONSOLE = "virtio_console"
        const val DEFAULT_FONT_SIZE = 13
        const val MIN_FONT_SIZE = 5
        const val MAX_FONT_SIZE = 50
        const val DEFAULT_FONT_FAMILY = "monospace"
        const val MAX_FONT_FILE_SIZE_BYTES = 15 * 1024 * 1024
        const val DEFAULT_SOCKS5_DELEGATED = 9050 // Orbot

        fun calculateDefaultMemoryMiB(context: Context): Int {
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            // Set default to min(1/2 host memory, 4096mb)
            return maxOf(
                minOf((memoryInfo.totalMem / (1024 * 1024) / 2).toInt(), 4096),
                MIN_MEMORY_MIB,
            )
        }

        fun networkConnectionPref(sharedPref: SharedPreferences): NetworkConnection = NetworkConnection.valueOf(sharedPref.getString(KEY_NETWORK_CONNECTION, NetworkConnection.FULL.name)!!)
        fun socks5DelegatePref(sharedPref: SharedPreferences) = sharedPref.getInt(KEY_SOCKS5_DELEGATE, DEFAULT_SOCKS5_DELEGATED)
        fun socks5LoopbackOkPref(sharedPref: SharedPreferences) = sharedPref.getBoolean(KEY_SOCKS5_LOOPBACK_OK, false)
        fun shareTimePref(sharedPref: SharedPreferences) = sharedPref.getBoolean(KEY_SHARE_TIME, true)
    }
}
