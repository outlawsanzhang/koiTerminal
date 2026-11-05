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
package com.android.virtualization.koiterminal.new2.core

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import com.android.virtualization.koiterminal.new2.ui.main.MainViewModel
import com.android.virtualization.koiterminal.new2.ui.main.ShortcutViewModel

object ShortcutHandler {
    fun dispatch(activity: ComponentActivity, event: KeyEvent): Boolean {
        val shortcutViewModel = ViewModelProvider(activity)[ShortcutViewModel::class.java]
        val mainViewModel = ViewModelProvider(activity)[MainViewModel::class.java]

        val globalMatch = shortcutViewModel.match(event, ShortcutScope.GLOBAL)

        // 1. Check Global Shortcuts
        when (globalMatch) {
            ShortcutAction.NEW_WINDOW -> {
                mainViewModel.createNewWindow()
                return true
            }
            ShortcutAction.NEW_TAB -> {
                mainViewModel.addTab()
                return true
            }
            ShortcutAction.OPEN_SETTINGS -> {
                mainViewModel.setShowSettings(true)
                return true
            }
            ShortcutAction.TOGGLE_DISPLAY -> {
                mainViewModel.toggleRemoteDesktopDialog()
                return true
            }
            else -> {}
        }

        val terminalMatch = shortcutViewModel.match(event, ShortcutScope.TERMINAL)

        // 2. Check Terminal Shortcuts
        when (terminalMatch) {
            ShortcutAction.CLOSE_TAB -> {
                mainViewModel.selectedTabId.value?.let { currentTabId ->
                    mainViewModel.closeTab(currentTabId)
                }
                return true
            }
            ShortcutAction.NEXT_TAB -> {
                val currentTabs = mainViewModel.tabs.value
                val currentTabId = mainViewModel.selectedTabId.value
                if (currentTabs.size > 1 && currentTabId != null) {
                    val currentIndex = currentTabs.indexOfFirst { it.id == currentTabId }
                    val nextIndex = (currentIndex + 1) % currentTabs.size
                    mainViewModel.selectTab(currentTabs[nextIndex].id)
                }
                return true
            }
            ShortcutAction.PREV_TAB -> {
                val currentTabs = mainViewModel.tabs.value
                val currentTabId = mainViewModel.selectedTabId.value
                if (currentTabs.size > 1 && currentTabId != null) {
                    val currentIndex = currentTabs.indexOfFirst { it.id == currentTabId }
                    val prevIndex = (currentIndex - 1 + currentTabs.size) % currentTabs.size
                    mainViewModel.selectTab(currentTabs[prevIndex].id)
                }
                return true
            }
            ShortcutAction.FONT_ZOOM_IN -> {
                val settingsViewModel =
                    com.android.virtualization.koiterminal.new2.ui.main.TerminalViewModel
                        .getSharedSettingsViewModel(activity.application)
                val currentSize = settingsViewModel.fontSize.value
                if (
                    currentSize <
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .MAX_FONT_SIZE
                ) {
                    settingsViewModel.setFontSize(currentSize + 1)
                }
                return true
            }
            ShortcutAction.FONT_ZOOM_OUT -> {
                val settingsViewModel =
                    com.android.virtualization.koiterminal.new2.ui.main.TerminalViewModel
                        .getSharedSettingsViewModel(activity.application)
                val currentSize = settingsViewModel.fontSize.value
                if (
                    currentSize >
                        com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
                            .MIN_FONT_SIZE
                ) {
                    settingsViewModel.setFontSize(currentSize - 1)
                }
                return true
            }
            ShortcutAction.FONT_ZOOM_RESET -> {
                val settingsViewModel =
                    com.android.virtualization.koiterminal.new2.ui.main.TerminalViewModel
                        .getSharedSettingsViewModel(activity.application)
                settingsViewModel.resetFontSize()
                return true
            }
            else -> {}
        }

        return false
    }
}
