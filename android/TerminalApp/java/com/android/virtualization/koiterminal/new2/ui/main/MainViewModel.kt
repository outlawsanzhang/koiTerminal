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
package com.android.virtualization.koiterminal.new2.ui.main

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.android.virtualization.koiterminal.NoLogger
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.SftpClient
import com.android.virtualization.koiterminal.new2.core.CopyAndRunParams
import com.android.virtualization.koiterminal.new2.core.InstallState
import com.android.virtualization.koiterminal.new2.core.Installer
import com.android.virtualization.koiterminal.new2.core.PendingCommand
import com.android.virtualization.koiterminal.new2.core.SourceUriVerifier
import com.android.virtualization.koiterminal.new2.core.TerminalAddress
import com.android.virtualization.koiterminal.new2.core.TerminalSessionType
import com.android.virtualization.koiterminal.new2.core.TerminalSessionRepository
import com.android.virtualization.koiterminal.new2.core.ThemeRepository
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.core.VmState
import com.android.virtualization.koiterminal.new2.core.VmUriHandler
import com.android.virtualization.koiterminal.new2.ui.MANDATORY_PERMISSIONS
import com.android.virtualization.koiterminal.new2.ui.MainActivity
import com.android.virtualization.koiterminal.new2.ui.SettingsDestination
import com.android.virtualization.koiterminal.new2.ui.TerminalIntentActivity
import com.android.virtualization.terminal.GuestPathSanitizer
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface MainUiState {
    data object Ready : MainUiState

    data object Stopped : MainUiState

    data object Booting : MainUiState

    data class Running(val terminalAddress: TerminalAddress?) : MainUiState

    data object Stopping : MainUiState

    sealed interface ErrorHandler {
        data class ReportBug(val error: Throwable) : ErrorHandler

        data object OomError : ErrorHandler

        data object RebootLoopError : ErrorHandler
    }

    data class Error(val handler: ErrorHandler) : MainUiState
}

data class TabDragInfo(
    val movingTabId: String? = null,
    val dragPosition: Offset = Offset.Zero,
    val virtualTargetIndex: Int = -1,
    val draggedTabOriginalIndex: Int = -1,
)

data class TabBarState(
    val tabs: List<TabInfo> = emptyList(),
    val dragInfo: TabDragInfo = TabDragInfo(),
)

sealed interface DisplayState {
    data object Hidden : DisplayState

    data object Normal : DisplayState

    data object Minimized : DisplayState
}

class MainViewModel(application: Application, savedStateHandle: SavedStateHandle) :
    AndroidViewModel(application) {
    val windowId: String =
        savedStateHandle["window_id"]
            ?: UUID.randomUUID()
                .toString()
                .also { savedStateHandle["window_id"] = it }
                .also { Log.d("MainViewModel", "windowId initialized/restored: $it") }

    var hasVmEverStarted = false

    private val _approvedCommand = MutableStateFlow<PendingCommand?>(null)
    val approvedCommand: StateFlow<PendingCommand?> = _approvedCommand.asStateFlow()

    private val _isIntentProcessed = MutableStateFlow(false)
    val isIntentProcessed: StateFlow<Boolean> = _isIntentProcessed.asStateFlow()

    val vmState = VmController.vmState

    private val _isInstalled = MutableStateFlow(false)
    val isInstalled: StateFlow<Boolean> = _isInstalled.asStateFlow()
    private var customConfigPath: String? =
        if (false) savedStateHandle[MainActivity.EXTRA_CONFIG_PATH] else null // disable for now

    private val _tabBarState = MutableStateFlow(TabBarState())
    val tabBarState: StateFlow<TabBarState> = _tabBarState.asStateFlow()

    val tabs: StateFlow<List<TabInfo>> =
        _tabBarState.map { it.tabs }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val tabDragInfo: StateFlow<TabDragInfo> =
        _tabBarState
            .map { it.dragInfo }
            .stateIn(viewModelScope, SharingStarted.Eagerly, TabDragInfo())

    private fun updateTabs(newTabs: List<TabInfo>) {
        _tabBarState.update { it.copy(tabs = newTabs) }
    }

    val movingTabId: StateFlow<String?> =
        tabDragInfo.map { it.movingTabId }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val dragPosition: StateFlow<Offset> =
        tabDragInfo
            .map { it.dragPosition }
            .stateIn(viewModelScope, SharingStarted.Eagerly, Offset.Zero)

    val virtualTargetIndex: StateFlow<Int?> =
        tabDragInfo
            .map { it.virtualTargetIndex }
            .stateIn(viewModelScope, SharingStarted.Eagerly, -1)

    val draggedTabOriginalIndex: Int
        get() = tabDragInfo.value.draggedTabOriginalIndex

    private val isFreeformWindow = MutableStateFlow(false)

    fun setIsFreeformWindow(value: Boolean) {
        isFreeformWindow.value = value
    }

    private val _selectedTabId = MutableStateFlow<String?>(null)
    val selectedTabId: StateFlow<String?> = _selectedTabId.asStateFlow()

    private val _displayState = MutableStateFlow<DisplayState>(DisplayState.Hidden)
    val displayState: StateFlow<DisplayState> = _displayState.asStateFlow()

    private val _remoteDesktopDialogState = MutableStateFlow(false)
    val remoteDesktopDialogState: StateFlow<Boolean> = _remoteDesktopDialogState.asStateFlow()

    private val _isFullscreen = MutableStateFlow(false)
    val isFullscreen: StateFlow<Boolean> = _isFullscreen.asStateFlow()

    private val _isImeVisible = MutableStateFlow(false)
    val isImeVisible: StateFlow<Boolean> = _isImeVisible.asStateFlow()

    private val _isPanZoomMode = MutableStateFlow(false)
    val isPanZoomMode: StateFlow<Boolean> = _isPanZoomMode.asStateFlow()

    private val _hasMouse = MutableStateFlow(false)
    val hasMouse: StateFlow<Boolean> = _hasMouse.asStateFlow()

    private val _hasPhysicalKeyboard = MutableStateFlow(false)
    val hasPhysicalKeyboard: StateFlow<Boolean> = _hasPhysicalKeyboard.asStateFlow()

    private val _isMouseLocked = MutableStateFlow(false)
    val isMouseLocked: StateFlow<Boolean> =
        combine(_isMouseLocked, _hasMouse) { locked, hasMouse -> locked && hasMouse }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _useDisplayAsTouchpad = MutableStateFlow(false)
    val useDisplayAsTouchpad: StateFlow<Boolean> = _useDisplayAsTouchpad.asStateFlow()

    private val _settingsRequest = MutableStateFlow<SettingsDestination?>(null)
    val settingsRequest: StateFlow<SettingsDestination?> = _settingsRequest.asStateFlow()

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    private val _showUrlForwardingOnboardingDialog = MutableStateFlow(false)
    val showUrlForwardingOnboardingDialog: StateFlow<Boolean> =
        _showUrlForwardingOnboardingDialog.asStateFlow()

    private val _showGlobalForwardingDialog = MutableStateFlow(false)
    val showGlobalForwardingDialog: StateFlow<Boolean> = _showGlobalForwardingDialog.asStateFlow()

    private val _isFontAdjustMode = MutableStateFlow(false)
    val isFontAdjustMode: StateFlow<Boolean> = _isFontAdjustMode.asStateFlow()

    private val _showIfError = MutableStateFlow(false)
    val showIfError: StateFlow<Boolean> = _showIfError.asStateFlow()

    private val _hasMandatoryPermissions = MutableStateFlow(true)
    val hasMandatoryPermissions: StateFlow<Boolean> = _hasMandatoryPermissions.asStateFlow()

    private val _permissionRequired = MutableStateFlow(false)
    val permissionRequired: StateFlow<Boolean> = _permissionRequired.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _errorEvent = MutableSharedFlow<MainUiState.ErrorHandler>(replay = 1)
    val errorEvent: SharedFlow<MainUiState.ErrorHandler> = _errorEvent.asSharedFlow()

    // Replay 1 event to ensure closeWindow is delivered reliably even if
    // LaunchedEffect subscribes after the event is emitted.
    private val _closeWindow =
        MutableSharedFlow<Unit>(
            replay = 1,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )
    val closeWindow: SharedFlow<Unit> = _closeWindow.asSharedFlow()

    private val _moveToBackground =
        MutableSharedFlow<Unit>(
            replay = 0,
            extraBufferCapacity = 1,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )
    val moveToBackground: SharedFlow<Unit> = _moveToBackground.asSharedFlow()

    fun moveToBackground() {
        viewModelScope.launch { _moveToBackground.emit(Unit) }
    }

    private val PREF_KEY_ASK_BEFORE_EXIT = "ask_before_exit_terminal"
    private val sharedPrefs by lazy {
        getApplication<Application>()
            .getSharedPreferences("terminal_prefs", android.content.Context.MODE_PRIVATE)
    }
    private val settingsPrefs by lazy {
        getApplication<Application>()
            .getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val _showExitVmDialog = MutableStateFlow(false)
    val showExitVmDialog: StateFlow<Boolean> = _showExitVmDialog.asStateFlow()

    private val _suppressExitVmDialog = MutableStateFlow(false)
    val suppressExitVmDialog: StateFlow<Boolean> = _suppressExitVmDialog.asStateFlow()

    fun setSuppressExitVmDialog(value: Boolean) {
        _suppressExitVmDialog.value = value
    }

    private var lastOomNotificationTime = 0L
    private val OOM_NOTIFICATION_THROTTLE_MS = 5000L
    private var isClosing = false
    private var isRestarting = false

    private val rebootTimestamps = mutableListOf<Long>()

    private val _isRebootLoopDetected = MutableStateFlow(false)
    val isRebootLoopDetected: StateFlow<Boolean> = _isRebootLoopDetected.asStateFlow()

    private fun checkAndTrackRebootLoop(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(rebootTimestamps) {
            rebootTimestamps.removeAll { now - it > REBOOT_LOOP_WINDOW_MS }
            rebootTimestamps.add(now)
            Log.i(
                "MainViewModel",
                "Reboot attempt tracked: count=${rebootTimestamps.size}/$REBOOT_LOOP_THRESHOLD_COUNT in ${REBOOT_LOOP_WINDOW_MS}ms",
            )
            return rebootTimestamps.size >= REBOOT_LOOP_THRESHOLD_COUNT
        }
    }

    fun clearRebootLoopCounter() {
        synchronized(rebootTimestamps) { rebootTimestamps.clear() }
        _isRebootLoopDetected.value = false
    }

    private fun emitErrorEvent(handler: MainUiState.ErrorHandler) {
        if (handler is MainUiState.ErrorHandler.OomError) {
            val currentTime = System.currentTimeMillis()
            if (currentTime - lastOomNotificationTime < OOM_NOTIFICATION_THROTTLE_MS) {
                return
            }
            lastOomNotificationTime = currentTime
        }
        Log.i("MainViewModel", "Emitting error event: $handler")
        viewModelScope.launch { _errorEvent.emit(handler) }
    }

    fun refreshPermissionState() {
        val context = getApplication<Application>()
        _hasMandatoryPermissions.value = MANDATORY_PERMISSIONS.all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun handleIntent(intent: Intent) {
        if (false) { // disable for now
            customConfigPath = intent.getStringExtra(MainActivity.EXTRA_CONFIG_PATH)
        }
        if (intent.action == MainActivity.ACTION_NEW_WINDOW) {
            Log.d("MainViewModel", "Launched via NEW_WINDOW shortcut")
        } else if (intent.action == MainActivity.ACTION_OPEN_SETTINGS) {
            _showSettings.value = true
        } else if (intent.action == MainActivity.ACTION_OPEN_SETTINGS_PORT) {
            _settingsRequest.value = SettingsDestination.Security
            _showSettings.value = true
        } else if (intent.action == MainActivity.ACTION_OPEN_SETTINGS_KEEP_AWAKE) {
            _settingsRequest.value = SettingsDestination.Advanced
            _showSettings.value = true
        } else if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                if (ThemeRepository.importTheme(getApplication(), uri)) {
                    _settingsRequest.value = SettingsDestination.Theming
                    _showSettings.value = true
                } else {
                    _snackbarMessage.value =
                        getApplication<Application>()
                            .getString(R.string.settings_theming_error_invalid)
                }

                // Clear the intent to avoid re-handling it on configuration changes.
                intent.data = null
                intent.action = null
            }
        } else if (intent.action == MainActivity.ACTION_PROMPT_GLOBAL_PORT_FORWARDING) {
            _showGlobalForwardingDialog.value = true
        } else if (intent.action == MainActivity.ACTION_PROMPT_URL_FORWARDING) {
            val prompted = VmUriHandler.getInstance(getApplication()).urlForwarderPrompted.value
            if (!prompted) {
                _showUrlForwardingOnboardingDialog.value = true
            }
        }

        val approvedCmd = intent.getStringExtra(TerminalIntentActivity.EXTRA_APPROVED_COMMAND)
        val destPath = intent.getStringExtra(TerminalIntentActivity.EXTRA_DESTINATION_PATH)
        val sourceUri = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        val goBackground = intent.getBooleanExtra(TerminalIntentActivity.EXTRA_GO_BACKGROUND, false)
        val callingUid =
            intent.getIntExtra(TerminalIntentActivity.EXTRA_CALLING_UID, Process.INVALID_UID)

        if (approvedCmd != null) {
            intent.removeExtra(TerminalIntentActivity.EXTRA_APPROVED_COMMAND)
            intent.removeExtra(TerminalIntentActivity.EXTRA_DESTINATION_PATH)
            intent.removeExtra(TerminalIntentActivity.EXTRA_GO_BACKGROUND)
            intent.removeExtra(TerminalIntentActivity.EXTRA_CALLING_UID)

            val copyAndRunParams =
                if (destPath != null && sourceUri != null) {
                    CopyAndRunParams(sourceUri, destPath, callingUid)
                } else {
                    null
                }
            val pending = PendingCommand(approvedCmd, goBackground, copyAndRunParams)
            Log.d("MainViewModel", "Received approved command: $pending")
            executeApprovedCommand(pending)
        }

        _isIntentProcessed.value = true
        checkAndRequestPermissions()
    }

    fun setGlobalForwardingDialog(show: Boolean) {
        _showGlobalForwardingDialog.value = show
    }

    fun enableGlobalAutoForwarding() {
        settingsPrefs.edit().putBoolean(SettingsViewModel.KEY_AUTO_FORWARD_ALL_PORTS, true).apply()
        _showGlobalForwardingDialog.value = false
        openSettings(SettingsDestination.Security)
    }

    fun setUrlForwardingPreference(enabled: Boolean) {
        VmUriHandler.getInstance(getApplication()).setUrlForwardingPreference(enabled)
        _showUrlForwardingOnboardingDialog.value = false
    }

    fun openSettings(destination: SettingsDestination) {
        _settingsRequest.value = destination
        _showSettings.value = true
        if (isFreeformWindow.value) {
            val current = _tabBarState.value.tabs
            if (current.none { it is SettingsTabInfo }) {
                updateTabs(current + SettingsTabInfo)
            }
            selectTab(SettingsTabInfo.ID)
        }
    }

    fun clearSettingsRequest() {
        _settingsRequest.value = null
    }

    fun setShowSettings(show: Boolean) {
        _showSettings.value = show
        if (!show) {
            clearSettingsRequest()
            if (isFreeformWindow.value) {
                performCloseTab(SettingsTabInfo.ID)
            }
        } else if (isFreeformWindow.value) {
            openSettings(SettingsDestination.Security)
        }
    }

    fun startFontAdjustMode() {
        _isFontAdjustMode.value = true
    }

    fun stopFontAdjustMode() {
        _isFontAdjustMode.value = false
    }

    fun clearSnackbarMessage() {
        _snackbarMessage.value = null
    }

    fun setShowIfError(enabled: Boolean) {
        _showIfError.value = enabled
    }

    fun toggleDisplay() {
        _displayState.value =
            if (_displayState.value == DisplayState.Hidden) {
                DisplayState.Normal
            } else {
                DisplayState.Hidden
            }
    }

    fun toggleRemoteDesktopDialog() {
        _remoteDesktopDialogState.value = !_remoteDesktopDialogState.value
    }

    fun setIsFullscreen(enabled: Boolean) {
        _isFullscreen.value = enabled
    }

    fun setIsImeVisible(visible: Boolean) {
        _isImeVisible.value = visible
    }

    fun setPanZoomMode(enabled: Boolean) {
        _isPanZoomMode.value = enabled
    }

    fun setMouseLocked(locked: Boolean) {
        _isMouseLocked.value = locked
    }

    fun setUseDisplayAsTouchpad(enabled: Boolean) {
        _useDisplayAsTouchpad.value = enabled
    }

    fun addTab() {
        val newId = TerminalSessionRepository.addSession(windowId)!!
        updateTabs(_tabBarState.value.tabs + TerminalTabInfo(newId))
        _selectedTabId.value = newId
    }

    fun addConsoleTab(): Boolean {
        val newId = TerminalSessionRepository.addSession(windowId, TerminalSessionType.CONSOLE)
        if (newId == null) return false
        updateTabs(_tabBarState.value.tabs + TerminalTabInfo(newId))
        _selectedTabId.value = newId
        return true
    }

    fun createNewWindow() {
        val context = getApplication<Application>()
        val intent =
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(intent)
    }

    private fun isLastGlobalTab(id: String): Boolean {
        val totalCount = TerminalSessionRepository.totalTabCount()
        return totalCount == 1 && _tabBarState.value.tabs.any { it.id == id }
    }

    fun closeTab(id: String) {
        val ask = sharedPrefs.getBoolean(PREF_KEY_ASK_BEFORE_EXIT, true)
        if (isLastGlobalTab(id) && ask) {
            _suppressExitVmDialog.value = false
            _showExitVmDialog.value = true
        } else {
            confirmExitVmWithoutDialog(id)
        }
    }

    fun confirmExitVm() {
        _showExitVmDialog.value = false
        if (_suppressExitVmDialog.value) {
            sharedPrefs.edit().putBoolean(PREF_KEY_ASK_BEFORE_EXIT, false).apply()
        }
        val lastTabId = _tabBarState.value.tabs.firstOrNull()?.id
        if (lastTabId != null) {
            performCloseTab(lastTabId)
        }
        VmController.stopInBackground()
    }

    private fun confirmExitVmWithoutDialog(id: String) {
        if (isLastGlobalTab(id)) {
            val lastTabId = _tabBarState.value.tabs.firstOrNull()?.id
            if (lastTabId != null) {
                performCloseTab(lastTabId)
            }
            VmController.stopInBackground()
        } else {
            performCloseTab(id)
        }
    }

    fun cancelExitVm() {
        _showExitVmDialog.value = false
    }

    private fun performCloseTab(id: String) {
        val currentList = _tabBarState.value.tabs
        val index = currentList.indexOfFirst { it.id == id }
        if (index != -1) {
            if (_selectedTabId.value == id) {
                val newSelectedTab =
                    if (index > 0) {
                        currentList[index - 1]
                    } else if (currentList.size > 1) {
                        currentList[1]
                    } else {
                        null
                    }
                _selectedTabId.value = newSelectedTab?.id
            }
            updateTabs(currentList.filter { it.id != id })
        }

        if (id == SettingsTabInfo.ID) {
            _showSettings.value = false
        } else {
            TerminalSessionRepository.removeSession(id)
        }

        if (_tabBarState.value.tabs.isEmpty()) {
            isClosing = true
        }
    }

    fun selectTab(id: String) {
        if (_tabBarState.value.tabs.any { it.id == id }) {
            _selectedTabId.value = id
            _displayState.value = DisplayState.Hidden
        }
    }

    // This is called when the user starts dragging a tab.
    // It records the ID of the dragged tab and saves its initial position (index).
    fun startDragging(tabId: String) {
        val originalIndex = _tabBarState.value.tabs.indexOfFirst { it.id == tabId }
        _tabBarState.update { state ->
            state.copy(
                dragInfo =
                    TabDragInfo(
                        movingTabId = tabId,
                        dragPosition = Offset.Zero,
                        virtualTargetIndex = originalIndex,
                        draggedTabOriginalIndex = originalIndex,
                    )
            )
        }
        selectTab(tabId)
    }

    // Updates the current pointer position as the tab is being dragged.
    fun updateDragPosition(position: Offset) {
        _tabBarState.update { state ->
            state.copy(dragInfo = state.dragInfo.copy(dragPosition = position))
        }
    }

    // Updates the target index where the dragged tab would land if dropped right now.
    fun updateVirtualTargetIndex(index: Int) {
        _tabBarState.update { state ->
            state.copy(dragInfo = state.dragInfo.copy(virtualTargetIndex = index))
        }
    }

    // Reorders the tab list without changing the state.
    private fun reorderTabList(
        tabs: List<TabInfo>,
        tabId: String,
        targetIndex: Int,
    ): List<TabInfo> {
        val currentTabs = tabs.toMutableList()
        val currentIndex = currentTabs.indexOfFirst { it.id == tabId }
        if (
            currentIndex == -1 ||
                targetIndex !in 0..currentTabs.lastIndex ||
                currentIndex == targetIndex
        ) {
            return tabs
        }
        val tab = currentTabs.removeAt(currentIndex)
        currentTabs.add(targetIndex, tab)
        return currentTabs
    }

    // Temporarily reorders the tabs list by moving the dragged tab to a new position.
    fun reorderTab(tabId: String, targetIndex: Int) {
        _tabBarState.update { state ->
            state.copy(tabs = reorderTabList(state.tabs, tabId, targetIndex))
        }
    }

    // This is called when the drag gesture finishes.
    // It updates the final tab order permanently and clears any temporary drag state.
    fun stopDragging() {
        val current = _tabBarState.value.dragInfo
        val movingId = current.movingTabId
        val targetIndex = current.virtualTargetIndex

        _tabBarState.update { state ->
            val nextTabs =
                if (
                    movingId != null &&
                        targetIndex != -1 &&
                        current.draggedTabOriginalIndex != -1 &&
                        targetIndex != current.draggedTabOriginalIndex
                ) {
                    reorderTabList(state.tabs, movingId, targetIndex)
                } else {
                    state.tabs
                }

            state.copy(tabs = nextTabs, dragInfo = TabDragInfo())
        }
        Log.d(
            "MainViewModelDrag",
            "stopDragging finished: nextStateTabs=${_tabBarState.value.tabs.map { it.id }}",
        )
    }

    val uiState: StateFlow<MainUiState> =
        VmController.vmState
            .map { vmState ->
                when (vmState) {
                    is VmState.Ready -> {
                        if (hasVmEverStarted && !isRestarting) {
                            MainUiState.Stopped
                        } else {
                            MainUiState.Ready
                        }
                    }
                    is VmState.Starting -> {
                        hasVmEverStarted = true
                        MainUiState.Booting
                    }
                    is VmState.Rebooting -> MainUiState.Booting
                    is VmState.Running -> MainUiState.Running(vmState.terminalAddress)
                    is VmState.Stopping -> MainUiState.Stopping
                    is VmState.Stopped -> {
                        if (hasVmEverStarted && !isRestarting) {
                            MainUiState.Stopped
                        } else {
                            MainUiState.Ready
                        }
                    }
                    is VmState.Error -> {
                        setIsImeVisible(false)
                        val handler =
                            if (vmState.cause is VmController.OomException) {
                                MainUiState.ErrorHandler.OomError
                            } else {
                                MainUiState.ErrorHandler.ReportBug(vmState.cause)
                            }
                        MainUiState.Error(handler)
                    }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = MainUiState.Ready,
            )

    fun startVm() {
        if (!hasMandatoryPermissions.value) {
            return
        }
        val currentState = VmController.vmState.value
        Log.d("MainViewModel", "startVm called, currentState=$currentState")
        if (currentState != VmState.Ready && currentState != VmState.Stopped) {
            Log.d("MainViewModel", "startVm ignored: VM is not in Ready/Stopped state")
            return
        }
        _permissionRequired.value = false
        isRestarting = false
        viewModelScope.launch { VmController.start(customConfigPath) }
    }

    fun onPermissionResult() {
        refreshPermissionState()
        _permissionRequired.value = false
    }

    fun stopVm() {
        VmController.stopInBackground()
    }

    fun checkAndRequestPermissions() {
        val context = getApplication<Application>()
        _permissionRequired.value = MANDATORY_PERMISSIONS.any {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        refreshPermissionState()
    }

    fun executeApprovedCommand(pending: PendingCommand) {
        _approvedCommand.value = pending

        // 1. Check install state
        val currentInstallState = Installer.installState.value
        if (currentInstallState !is InstallState.Installed) {
            Log.d("MainViewModel", "VM not installed. Triggering automatic installation.")
            Installer.install()
            return
        }

        // Capture whether the VM was ALREADY running at the moment this command was approved.
        // This distinguishes a true warm start (where the user is actively using the VM) from a
        // cold start (where the VM was booted specifically for this intent).
        val isWarmStart = VmController.vmState.value is VmState.Running

        // 2. Handle Copy & Run (if copyAndRunParams is present)
        if (pending.copyAndRunParams != null) {
            handleCopyAndRun(pending, isWarmStart)
            return
        }

        // 3. Execute approved command
        executeApprovedCommandInternal(pending, isWarmStart)
    }

    private fun handleCopyAndRun(pending: PendingCommand, isWarmStart: Boolean) {
        val params = pending.copyAndRunParams ?: return
        viewModelScope.launch {
            try {
                val currentState = VmController.vmState.value
                if (currentState !is VmState.Running && currentState !is VmState.Starting) {
                    startVm()
                }

                // Wait for SFTP client to become available, or abort if VM enters an error/stopped
                // state.
                val sftp =
                    VmController.sftpClient
                        .combine(VmController.vmState) { sftp, state ->
                            if (sftp != null) {
                                sftp
                            } else if (
                                state is VmState.Error ||
                                    (state is VmState.Stopped && hasVmEverStarted)
                            ) {
                                throw IOException("VM failed to start or entered error state")
                            } else {
                                null
                            }
                        }
                        .filterNotNull()
                        .first()

                performCopyAndRun(sftp, params)

                // File transfer succeeded! Create tab and execute command in the guest.
                executeApprovedCommandInternal(pending.copy(copyAndRunParams = null), isWarmStart)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to copy and run for $pending", e)
                _approvedCommand.value = null
                _snackbarMessage.value =
                    getApplication<Application>().getString(R.string.copy_and_run_failed)
            }
        }
    }

    private fun executeApprovedCommandInternal(pending: PendingCommand, isWarmStart: Boolean) {
        if (isWarmStart) {
            Log.d(
                "MainViewModel",
                "Warm start: VM is already running. Creating a new tab for approved command.",
            )
            val newId = TerminalSessionRepository.addSession(windowId)!!
            TerminalSessionRepository.setPendingCommand(newId, pending)
            updateTabs(_tabBarState.value.tabs + TerminalTabInfo(newId))
            _selectedTabId.value = newId
            _approvedCommand.value = null
        } else {
            Log.d("MainViewModel", "Cold start: Reusing initial tab for approved command.")
            val currentTabs = _tabBarState.value.tabs
            val targetTabId =
                currentTabs.firstOrNull()?.id ?: TerminalSessionRepository.addSession(windowId)!!
            TerminalSessionRepository.setPendingCommand(targetTabId, pending)
            _selectedTabId.value = targetTabId
            _approvedCommand.value = null
            if (VmController.vmState.value !is VmState.Running) {
                startVm()
            }
        }
    }

    private suspend fun performCopyAndRun(sftp: SftpClient, params: CopyAndRunParams) =
        withContext(Dispatchers.IO) {
            val context = getApplication<Application>()
            // 1. Security verification (confused deputy, URI spoofing, cross-user DLP)
            SourceUriVerifier.validateSourceUri(context, params.sourceUri, params.callingUid)

            // 2. Path sanitization (must resolve under /home/droid/ without .. traversal)
            val guestPath = GuestPathSanitizer.sanitize(params.relativeDestinationPath)

            // 3. Ensure parent directories exist in the guest
            ensureGuestParentDirectoriesExist(sftp, guestPath)

            // 4. Open PFD and transfer file
            val pfd =
                context.contentResolver.openFileDescriptor(params.sourceUri, "r")
                    ?: throw IOException(
                        "Failed to open file descriptor for URI: ${params.sourceUri}"
                    )
            pfd.use { sftp.writeFile(guestPath, it, sftp.generateTransferId()) }
        }

    private fun ensureGuestParentDirectoriesExist(sftp: SftpClient, guestPath: String) {
        val parentPath = java.nio.file.Paths.get(guestPath).parent?.toString() ?: return
        if (parentPath == GuestPathSanitizer.GUEST_HOME_DIR) return

        val relativeParent = parentPath.removePrefix("${GuestPathSanitizer.GUEST_HOME_DIR}/")
        val segments = relativeParent.split('/').filter { it.isNotEmpty() }

        var currentPath = GuestPathSanitizer.GUEST_HOME_DIR
        for (segment in segments) {
            currentPath = "$currentPath/$segment"
            // We only catch "No such file" (SFTP_STATUS_NO_SUCH_FILE) to indicate that the
            // directory does not exist yet and must be created. All other IOExceptions
            // (e.g. PermissionDenied, ConnectionLost, SocketClosed) are rethrown so we don't
            // falsely assume the directory is missing and attempt a doomed createDirectory().
            val stat =
                try {
                    sftp.stat(currentPath)
                } catch (e: IOException) {
                    if (e.message?.contains("No such file", ignoreCase = true) == true) {
                        null
                    } else {
                        throw e
                    }
                }
            if (stat == null) {
                try {
                    sftp.createDirectory(currentPath)
                } catch (e: Exception) {
                    val verifyStat =
                        try {
                            sftp.stat(currentPath)
                        } catch (statEx: IOException) {
                            null
                        }
                    if (
                        verifyStat?.isDir != true &&
                            !isSymlinkToDirectoryUnderHome(sftp, currentPath)
                    ) {
                        throw IOException("Failed to create parent directory '$currentPath'", e)
                    }
                }
            } else if (stat.isDir) {
                // Real directory inside /home/droid — safe to proceed.
                continue
            } else {
                // stat.isDir is false. This path is either a file, a broken symlink,
                // a symlink to a file, or a symlink to a directory.
                //
                // We test if it is a symlink to a directory inside /home/droid by attempting
                // listDir():
                // - If listDir() succeeds: It's a symlink to a directory inside /home/droid ->
                // Safe!
                // - If listDir() throws SecurityException: It's a symlink to outside /home/droid ->
                // Security violation!
                // - If listDir() throws IOException: It's a file, broken symlink, etc. -> Not a
                // directory!
                if (!isSymlinkToDirectoryUnderHome(sftp, currentPath)) {
                    throw IOException(
                        "Path '$currentPath' exists but is not a valid directory or allowed symlink"
                    )
                }
            }
        }
    }

    /**
     * Checks if [path] is a symlink that resolves to a valid directory inside `/home/droid`.
     *
     * [sftp.listDir] invokes `SFTP_FXP_REALPATH` in JNI, which resolves all symlinks and verifies
     * that the canonical path starts with `/home/droid/`.
     *
     * @return `true` if [path] is a symlink to a directory inside `/home/droid`.
     * @throws SecurityException If [path] is a symlink pointing outside `/home/droid`.
     */
    private fun isSymlinkToDirectoryUnderHome(sftp: SftpClient, path: String): Boolean {
        return try {
            sftp.listDir(path)
            true
        } catch (e: SecurityException) {
            // sftp_client_jni detected a path traversal outside /home/droid!
            // Rethrow so the caller receives the SecurityException.
            throw e
        } catch (e: IOException) {
            // Not a directory, broken symlink, or I/O error.
            false
        }
    }

    private fun resetSessions() {
        TerminalSessionRepository.reset(windowId)
        val activeSessions =
            TerminalSessionRepository.sessions.value.filter { it.windowId == windowId }
        updateTabs(activeSessions.map { TerminalTabInfo(it.id) })
        _selectedTabId.value = activeSessions.firstOrNull()?.id
    }

    fun restartVm() {
        if (isClosing) return
        resetSessions()
        if (VmController.vmState.value is VmState.Rebooting) {
            isRestarting = true
            VmController.reset()
        } else {
            isRestarting = true
            stopVm()
        }
    }

    override fun onCleared() {
        super.onCleared()
        TerminalSessionRepository.removeSessionsForWindow(windowId)
        TerminalSessionRepository.updateTabCount(windowId, 0)
        // Stop the VM only when there are no active tabs (including Settings) across all windows.
        if (TerminalSessionRepository.totalTabCount() == 0) {
            VmController.stopInBackground()
        }
    }

    init {
        VmController.reset()

        val initialSessions =
            TerminalSessionRepository.sessions.value.filter { it.windowId == windowId }
        updateTabs(initialSessions.map { TerminalTabInfo(it.id) })

        viewModelScope.launch {
            tabs.collect { currentTabs ->
                TerminalSessionRepository.updateTabCount(windowId, currentTabs.size)
            }
        }

        Log.d(
            "MainViewModel",
            "init: windowId=$windowId, initialSessions size=${initialSessions.size}",
        )

        if (initialSessions.isEmpty()) {
            Log.d("MainViewModel", "init: No session for window $windowId, creating one.")
            val newId = TerminalSessionRepository.addSession(windowId)!!
            updateTabs(listOf(TerminalTabInfo(newId)))
            _selectedTabId.value = newId
        } else {
            _selectedTabId.value = initialSessions.first().id
        }

        // Observe tabs to automatically close the activity when its last tab (including Settings)
        // is removed.
        viewModelScope.launch {
            var hasHadTabs = false
            combine(tabs, movingTabId) { currentTabs, movingId -> currentTabs to movingId }
                .collect { (currentTabs, movingId) ->
                    if (currentTabs.isNotEmpty()) {
                        hasHadTabs = true
                    }
                    if (currentTabs.isEmpty() && movingId == null) {
                        _selectedTabId.value = null
                        if (hasHadTabs) {
                            isClosing = true
                            _closeWindow.emit(Unit)
                        }
                    } else if (
                        _selectedTabId.value == null ||
                            currentTabs.none { it.id == _selectedTabId.value }
                    ) {
                        val terminalTabs = currentTabs.filterIsInstance<TerminalTabInfo>()
                        _selectedTabId.value =
                            terminalTabs.firstOrNull()?.id ?: currentTabs.firstOrNull()?.id
                    }
                }
        }

        val context = getApplication<Application>()
        viewModelScope.launch {
            NoLogger.oomEvents.collect { emitErrorEvent(MainUiState.ErrorHandler.OomError) }
        }

        viewModelScope.launch {
            VmController.vmState.collect { vmState ->
                if (vmState is VmState.Error) {
                    val handler =
                        if (vmState.cause is VmController.OomException) {
                            MainUiState.ErrorHandler.OomError
                        } else {
                            MainUiState.ErrorHandler.ReportBug(vmState.cause)
                        }
                    emitErrorEvent(handler)
                }
            }
        }

        val inputManager = context.getSystemService(InputManager::class.java)
        val mouseDeviceIds = mutableSetOf<Int>()
        val keyboardDeviceIds = mutableSetOf<Int>()
        val updateDeviceStatus = {
            val currentIds = inputManager.inputDeviceIds.toSet()
            // Remove devices that are no longer connected
            mouseDeviceIds.retainAll(currentIds)
            keyboardDeviceIds.retainAll(currentIds)

            // Add devices that are currently identified as a mouse or keyboard
            for (id in currentIds) {
                val device = inputManager.getInputDevice(id) ?: continue
                if (device.isVirtual) continue

                if (device.sources and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE) {
                    mouseDeviceIds.add(id)
                }

                // Only consider real keyboards that have control, alt, and esc keys.
                // This filters out internal system buttons (power, volume).
                val isKeyboard =
                    (device.sources and InputDevice.SOURCE_KEYBOARD) ==
                        InputDevice.SOURCE_KEYBOARD &&
                        device
                            .hasKeys(
                                KeyEvent.KEYCODE_CTRL_LEFT,
                                KeyEvent.KEYCODE_ALT_LEFT,
                                KeyEvent.KEYCODE_ESCAPE,
                            )
                            .all { it }
                if (isKeyboard) {
                    keyboardDeviceIds.add(id)
                }
            }
            val wasPhysicalKeyboardConnected = _hasPhysicalKeyboard.value
            _hasPhysicalKeyboard.value = keyboardDeviceIds.isNotEmpty()
            if (!wasPhysicalKeyboardConnected && _hasPhysicalKeyboard.value) {
                _isImeVisible.value = false
            }
            _hasMouse.value = mouseDeviceIds.isNotEmpty()
        }
        updateDeviceStatus()
        inputManager.registerInputDeviceListener(
            object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(deviceId: Int) {
                    updateDeviceStatus()
                }

                override fun onInputDeviceRemoved(deviceId: Int) {
                    updateDeviceStatus()
                }

                override fun onInputDeviceChanged(deviceId: Int) {
                    updateDeviceStatus()
                }
            },
            null,
        )

        // Observe installation and UI states to manage VM lifecycle.
        viewModelScope.launch {
            hasMandatoryPermissions.collectLatest { hasMandatory ->
                if (hasMandatory) {
                    launch {
                        Installer.installState.collectLatest { installState ->
                            _isInstalled.value = installState is InstallState.Installed
                            if (installState is InstallState.Installed) {
                                // Reset sessions to start fresh upon installation completion.
                                resetSessions()

                                val pending = _approvedCommand.value
                                if (pending != null) {
                                    executeApprovedCommand(pending)
                                }

                                // Once installed, start observing UI state and trigger VM startup
                                // whenever it returns to a Ready state, ensuring intent processing
                                // is complete and no security warning is pending.
                                combine(uiState, isIntentProcessed, isRebootLoopDetected) {
                                        state,
                                        processed,
                                        rebootLoop ->
                                        state is MainUiState.Ready && processed && !rebootLoop
                                    }
                                    .collect { shouldStart ->
                                        if (shouldStart) {
                                            startVm()
                                        }
                                    }
                            } else {
                                // If installation is removed or checking, reset flags and UI.
                                // FIXME: when VM is deleted in the background, this gets stuck
                                hasVmEverStarted = false
                                _showSettings.value = false
                                clearRebootLoopCounter()
                            }
                        }
                    }

                    launch { VmController.sessionDiscarded.collect { id -> closeTab(id) } }
                    launch {
                        VmController.vmState.collect { state ->
                            if (state is VmState.Rebooting) {
                                if (checkAndTrackRebootLoop()) {
                                    Log.w(
                                        "MainViewModel",
                                        "Reboot loop detected. Halting automatic restarts.",
                                    )
                                    _isRebootLoopDetected.value = true
                                    hasVmEverStarted = false
                                    VmController.reset()
                                    emitErrorEvent(MainUiState.ErrorHandler.RebootLoopError)
                                } else {
                                    restartVm()
                                }
                            } else if (state is VmState.Stopped && isRestarting) {
                                hasVmEverStarted = false
                                VmController.reset()
                            }
                        }
                    }
                    launch {
                        TerminalSessionRepository.sessions.collect { sessions ->
                            if (sessions.isEmpty()) {
                                stopVm()
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val REBOOT_LOOP_WINDOW_MS = 180_000L
        private const val REBOOT_LOOP_THRESHOLD_COUNT = 3
    }
}

sealed interface TabInfo {
    val id: String
}

data class TerminalTabInfo(override val id: String) : TabInfo

data object SettingsTabInfo : TabInfo {
    const val ID = "settings"
    override val id: String = ID
}
