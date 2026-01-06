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

import android.app.Application
import android.content.ComponentCallbacks
import android.content.SharedPreferences
import android.content.res.Configuration
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.TerminalTheme
import com.android.virtualization.koiterminal.new2.core.ThemeRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel for theme management.
 *
 * It combines the available themes from the repository and determines the current theme based on
 * system settings and user preferences.
 */
class ThemeViewModel(application: Application) : AndroidViewModel(application) {
    private val _errorEvent = MutableSharedFlow<String>()
    val errorEvent: SharedFlow<String> = _errorEvent.asSharedFlow()

    val allThemes: StateFlow<List<TerminalTheme>> =
        combine(ThemeRepository.themePresets, ThemeRepository.importedThemes) { presets, imported ->
                (presets + imported).sortedBy { it.name }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isColorSwitchingEnabled =
        MutableStateFlow(ThemeRepository.isColorSwitchingEnabled())
    val isColorSwitchingEnabled: StateFlow<Boolean> = _isColorSwitchingEnabled.asStateFlow()

    private val _selectedDarkTheme = MutableStateFlow(ThemeRepository.getSelectedDarkTheme())
    val selectedDarkTheme: StateFlow<TerminalTheme> = _selectedDarkTheme.asStateFlow()

    private val _selectedLightTheme = MutableStateFlow(ThemeRepository.getSelectedLightTheme())
    val selectedLightTheme: StateFlow<TerminalTheme> = _selectedLightTheme.asStateFlow()

    private val _selectedPersistentTheme =
        MutableStateFlow(ThemeRepository.getSelectedPersistentTheme())
    val selectedPersistentTheme: StateFlow<TerminalTheme> = _selectedPersistentTheme.asStateFlow()

    private val _currentTheme = MutableStateFlow<TerminalTheme?>(null)
    val currentTheme: StateFlow<TerminalTheme?> = _currentTheme.asStateFlow()

    private val sharedPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        updateCurrentTheme()
    }

    private val componentCallbacks =
        object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                updateCurrentTheme(newConfig)
            }

            override fun onLowMemory() {}
        }

    init {
        ThemeRepository.initialize(application)
        ThemeRepository.registerPreferenceChangeListener(sharedPrefListener)
        application.registerComponentCallbacks(componentCallbacks)

        viewModelScope.launch { allThemes.collect { updateCurrentTheme() } }
    }

    fun importTheme(uri: Uri) {
        viewModelScope.launch {
            if (!ThemeRepository.importTheme(getApplication(), uri)) {
                _errorEvent.emit(
                    getApplication<Application>().getString(R.string.settings_theming_error_invalid)
                )
            }
        }
    }

    fun setColorSwitchingEnabled(enabled: Boolean) {
        ThemeRepository.setColorSwitchingEnabled(enabled)
    }

    fun setSelectedDarkTheme(theme: TerminalTheme) {
        ThemeRepository.setSelectedDarkTheme(theme)
    }

    fun setSelectedLightTheme(theme: TerminalTheme) {
        ThemeRepository.setSelectedLightTheme(theme)
    }

    fun setSelectedPersistentTheme(theme: TerminalTheme) {
        ThemeRepository.setSelectedPersistentTheme(theme)
    }

    fun deleteImportedTheme(theme: TerminalTheme) {
        ThemeRepository.deleteImportedTheme(getApplication(), theme)
    }

    private fun updateCurrentTheme(config: Configuration? = null) {
        _isColorSwitchingEnabled.value = ThemeRepository.isColorSwitchingEnabled()
        _selectedDarkTheme.value = ThemeRepository.getSelectedDarkTheme()
        _selectedLightTheme.value = ThemeRepository.getSelectedLightTheme()
        _selectedPersistentTheme.value = ThemeRepository.getSelectedPersistentTheme()

        if (_isColorSwitchingEnabled.value) {
            val currentConfig = config ?: getApplication<Application>().resources.configuration
            val uiMode = currentConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val isSystemDark = uiMode == Configuration.UI_MODE_NIGHT_YES

            val darkTheme = _selectedDarkTheme.value
            val lightTheme = _selectedLightTheme.value

            val finalTheme =
                if (isSystemDark) {
                    resolveTheme(darkTheme, isDarkRequest = true)
                } else {
                    resolveTheme(lightTheme, isDarkRequest = false)
                }

            _currentTheme.value = finalTheme
        } else {
            _currentTheme.value = _selectedPersistentTheme.value
        }
    }

    private fun resolveTheme(theme: TerminalTheme, isDarkRequest: Boolean): TerminalTheme? {
        if (isDarkRequest && theme == ThemeRepository.FOLLOW_LIGHT) {
            val lightTheme = _selectedLightTheme.value
            if (lightTheme == ThemeRepository.FOLLOW_DARK) {
                val name =
                    getApplication<Application>()
                        .getString(R.string.settings_theming_default_dark_theme)
                return ThemeRepository.findThemeByName(name)
            }
            return lightTheme
        }
        if (!isDarkRequest && theme == ThemeRepository.FOLLOW_DARK) {
            val darkTheme = _selectedDarkTheme.value
            if (darkTheme == ThemeRepository.FOLLOW_LIGHT) {
                val name =
                    getApplication<Application>()
                        .getString(R.string.settings_theming_default_light_theme)
                return ThemeRepository.findThemeByName(name)
            }
            return darkTheme
        }
        return theme
    }

    override fun onCleared() {
        super.onCleared()
        ThemeRepository.unregisterPreferenceChangeListener(sharedPrefListener)
        getApplication<Application>().unregisterComponentCallbacks(componentCallbacks)
    }

    companion object {
        val FOLLOW_LIGHT = ThemeRepository.FOLLOW_LIGHT
        val FOLLOW_DARK = ThemeRepository.FOLLOW_DARK
    }
}
