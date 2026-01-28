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
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display.DEFAULT_DISPLAY
import android.view.WindowManager.LayoutParams.TYPE_APPLICATION
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.ConsoleView
import com.android.virtualization.koiterminal.new2.core.PendingCommand
import com.android.virtualization.koiterminal.new2.core.TerminalAddress
import com.android.virtualization.koiterminal.new2.core.TerminalSessionRepository
import com.android.virtualization.koiterminal.new2.core.TerminalSessionType
import com.android.virtualization.koiterminal.new2.core.TtyView
import com.android.virtualization.koiterminal.new2.core.TtydView
import com.android.virtualization.koiterminal.new2.core.TtyCView
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.util.LoggingMutableStateFlow
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface TerminalUiState {
    data object Initializing : TerminalUiState

    data object Connecting : TerminalUiState

    data object Ready : TerminalUiState

    data object Disconnected : TerminalUiState

    data object Error : TerminalUiState
}

class TerminalViewModel(application: Application) : AndroidViewModel(application) {
    private var sessionId: String? = null
    private val _pendingCommandToExecute = MutableStateFlow<PendingCommand?>(null)
    val pendingCommandToExecute: StateFlow<PendingCommand?> = _pendingCommandToExecute.asStateFlow()

    fun clearPendingCommand() {
        val sId = sessionId ?: return
        _pendingCommandToExecute.value = null
        viewModelScope.launch { TerminalSessionRepository.clearPendingCommand(sId) }
    }

    private val _uiState =
        LoggingMutableStateFlow<TerminalUiState>(
            MutableStateFlow(TerminalUiState.Initializing),
            "TerminalViewModel",
        )
    val uiState: StateFlow<TerminalUiState> = _uiState.asStateFlow()

    private val _title = MutableStateFlow<String>(application.getString(R.string.app_name))
    val title: StateFlow<String> = _title.asStateFlow()

    private val context: Context by lazy {
        val dm = application.getSystemService(DisplayManager::class.java)
        val disp = dm.getDisplay(DEFAULT_DISPLAY)
        application.createDisplayContext(disp).createWindowContext(TYPE_APPLICATION, null)
    }
    private var ttydView: TtydView? = null
    private var consoleView: TtyCView? = null // a copy of the global one
    private var isConsole: Boolean? = null

    fun getOrCreateView(sessionId: String, terminalAddress: TerminalAddress?): TtyView? {
        this.sessionId = sessionId
        if (isConsole == null) {
            isConsole = TerminalSessionRepository.consoleSession?.id == sessionId
        }
        return if (isConsole!!) {
            getOrCreateTtyCView(sessionId)
        } else {
            if (terminalAddress == null) return null
            getOrCreateTtydView(sessionId, terminalAddress)
        }
    }

    fun getOrCreateTtyCView(sessionId: String): TtyCView? { // not in companion object because it needs to modify _uiState
        var glob: TtyCView? = null
        synchronized(globalConsoleViewMutex) {
            if (globalConsoleView == null && consoleView == null) { // fresh state
                Log.d("TerminalViewModel", "Creating new TtyCView")
                globalConsoleView = 
                    TtyCView(context).apply {
                        setTerminalViewClient(asViewClient())
                        onTerminalReady = { _uiState.value = TerminalUiState.Ready }
                        onTerminalDisconnected = { _uiState.value = TerminalUiState.Disconnected }
                        onSessionDiscard = { VmController.requestSessionDiscard(sessionId) }
                        onTitleChanged = { title -> _title.value = title }

                        val session = VmController.consoleIO!!.getOrCreateTerminalSession(asSessionClient())
                        attachSession(session) // this calls onTerminalReady... maybe just call here?
                    }
            }
            glob = globalConsoleView
        }

        if (consoleView == null) { // global consoleView is ready, but this view model is new
            consoleView = glob

            viewModelScope.launch {
                sharedThemeViewModel.currentTheme
                    .collect { theme ->
                        if (theme != null) {
                            consoleView?.setTheme(theme)
                        }
                    }
            }

            viewModelScope.launch {
                sharedSettingsViewModel.fontFamily
                    .collect { fontFamily ->
                        consoleView?.let { consoleView ->
                            if (fontFamily == SettingsViewModel.DEFAULT_FONT_FAMILY) {
                                consoleView.setTypeface(Typeface.MONOSPACE) // from TermuxView
                            } else {
                                sharedSettingsViewModel.getFontFile(fontFamily)?.let { localFont ->
                                    Typeface.createFromFile(localFont)?.let { typeface ->
                                        consoleView.setTypeface(typeface) // from TermuxView
                                    }
                                }
                            }
                        }
                    }
            }
        } else if (glob == null) {
            // consoleView is present, but globalConsoleView is discarded
            consoleView = null
        }

        return consoleView!!
    }

    fun getOrCreateTtydView(sessionId: String, terminalAddress: TerminalAddress): TtydView {
        if (ttydView == null) {
            Log.d("TerminalViewModel", "Creating new TtydView")
            _uiState.value = TerminalUiState.Connecting
            ttydView =
                TtydView(context).apply {
                    onTerminalReady = { _uiState.value = TerminalUiState.Ready }
                    onTerminalDisconnected = { _uiState.value = TerminalUiState.Disconnected }
                    onSessionDiscard = { VmController.requestSessionDiscard(sessionId) }
                    onTitleChanged = { title -> _title.value = title }
                    showError = { _uiState.value = TerminalUiState.Error }
                    onFontSizeChanged = { preferredSize ->
                        sharedSettingsViewModel.setFontSize(preferredSize, isManual = true)
                    }
                    onFontSizeResetRequested = { sharedSettingsViewModel.resetFontSize() }
                    load(terminalAddress)
                }

            viewModelScope.launch {
                combine(uiState, TerminalSessionRepository.pendingCommands) { state, pendingCmds ->
                        if (state == TerminalUiState.Ready) {
                            pendingCmds[sessionId]
                        } else {
                            null
                        }
                    }
                    .collect { pending ->
                        if (pending != null) {
                            _pendingCommandToExecute.value = pending
                        }
                    }
            }

            viewModelScope.launch {
                combine(sharedThemeViewModel.currentTheme, uiState) { theme, state ->
                        Pair(theme, state)
                    }
                    .collect { (theme, state) ->
                        if (theme != null && state == TerminalUiState.Ready) {
                            ttydView?.setTheme(theme)
                        }
                    }
            }

            viewModelScope.launch {
                combine(
                        sharedSettingsViewModel.fontSize,
                        sharedSettingsViewModel.isManualZoom,
                        uiState,
                    ) { fontSize, isManualZoom, state ->
                        Triple(fontSize, isManualZoom, state)
                    }
                    .collect { (fontSize, isManualZoom, state) ->
                        if (state == TerminalUiState.Ready) {
                            ttydView?.setPreferredFontSize(fontSize, isManualZoom)
                        }
                    }
            }

            viewModelScope.launch {
                combine(sharedSettingsViewModel.fontFamily, uiState) { fontFamily, state ->
                        Pair(fontFamily, state)
                    }
                    .collect { (fontFamily, state) ->
                        if (state == TerminalUiState.Ready) {
                            val localFont = sharedSettingsViewModel.getLocalFontBase64(fontFamily)
                            if (localFont != null) {
                                val (base64, format) = localFont
                                ttydView?.injectLocalFont(fontFamily, base64, format)
                            }
                            ttydView?.setFontFamily(fontFamily)
                        }
                    }
            }
        } else {
            if (ttydView?.isTerminalReady() == true) {
                _uiState.value = TerminalUiState.Ready
            }
        }
        return ttydView!!
    }

    fun terminalClose() {
        when (val it = isConsole) {
            null -> return
            true -> {
                consoleView = null
                closeConsoleView()
            }
            false -> {
                ttydView?.terminalClose()
                ttydView = null
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        Log.d("TerminalViewModel", "Clearing views")
        when (val it = isConsole) {
            null -> return
            true -> {
                consoleView = null
                closeConsoleView()
            }
            false -> {
                ttydView?.terminalClose()
                ttydView = null
            }
        }
    }

    private val sharedThemeViewModel: ThemeViewModel
        get() = getSharedThemeViewModel(getApplication())

    private val sharedSettingsViewModel: SettingsViewModel
        get() = getSharedSettingsViewModel(getApplication())

    companion object {
        private var _sharedThemeViewModel: ThemeViewModel? = null
        private var _sharedSettingsViewModel: SettingsViewModel? = null
        private var globalConsoleView: TtyCView? = null // this should be global
        private var globalConsoleViewMutex = object {}

        fun closeConsoleView() {
            globalConsoleView = null
        }

        fun sendKeyboardStateToConsoleView(hasPhysicalKeyboard: Boolean) {
            globalConsoleView?.hasPhysicalKeyboard = hasPhysicalKeyboard
        }

        fun getSharedThemeViewModel(application: Application): ThemeViewModel {
            if (_sharedThemeViewModel == null) {
                _sharedThemeViewModel = ThemeViewModel(application)
            }
            return _sharedThemeViewModel!!
        }

        fun getSharedSettingsViewModel(application: Application): SettingsViewModel {
            if (_sharedSettingsViewModel == null) {
                _sharedSettingsViewModel = SettingsViewModel(application)
            }
            return _sharedSettingsViewModel!!
        }
    }
}
