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

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import com.android.virtualization.koiterminal.R
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Repository for terminal themes.
 *
 * It manages both preset themes (from assets) and imported themes (from internal storage). It also
 * persists the selected theme names in SharedPreferences.
 */
object ThemeRepository {
    private const val TAG = "ThemeRepository"
    private const val PREFS_NAME = "terminal_themes"
    private const val KEY_SELECTED_DARK_THEME = "selected_dark_theme"
    private const val KEY_SELECTED_LIGHT_THEME = "selected_light_theme"
    private const val KEY_COLOR_SWITCHING_ENABLED = "color_switching_enabled"
    private const val KEY_SELECTED_PERSISTENT_THEME = "selected_persistent_theme"

    private const val FOLLOW_LIGHT_NAME = "USE_LIGHT_THEME"
    private const val FOLLOW_DARK_NAME = "USE_DARK_THEME"

    /** Special themes representing the "follow other mode" options. */
    val FOLLOW_LIGHT = TerminalTheme(name = FOLLOW_LIGHT_NAME)
    val FOLLOW_DARK = TerminalTheme(name = FOLLOW_DARK_NAME)

    private val _themePresets = MutableStateFlow<List<TerminalTheme>>(emptyList())
    private val _importedThemes = MutableStateFlow<List<TerminalTheme>>(emptyList())

    val themePresets: StateFlow<List<TerminalTheme>> = _themePresets.asStateFlow()
    val importedThemes: StateFlow<List<TerminalTheme>> = _importedThemes.asStateFlow()

    private var sharedPref: SharedPreferences? = null
    private var defaultDarkName: String = ""
    private var defaultLightName: String = ""
    private var invalidSuffix: String = ""

    fun initialize(application: Application) {
        if (sharedPref != null) return
        sharedPref = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        defaultDarkName = application.getString(R.string.settings_theming_default_dark_theme)
        defaultLightName = application.getString(R.string.settings_theming_default_light_theme)
        invalidSuffix = application.getString(R.string.settings_theming_suffix_invalid)

        loadPresets(application)
        loadImportedThemes(application)
    }

    private fun loadPresets(application: Application) {
        val themes = mutableListOf<TerminalTheme>()
        val assetManager = application.assets
        try {
            assetManager.list("themes")?.forEach { fileName ->
                try {
                    assetManager.open("themes/$fileName").use { inputStream ->
                        AlacrittyThemeParser.parse(inputStream, fileName.substringBeforeLast("."))
                            ?.let {
                                val suffix =
                                    application.getString(R.string.settings_theming_suffix_preset)
                                themes.add(it.copy(name = "${it.name}$suffix", isPreset = true))
                            } ?: Log.e(TAG, "Failed to parse preset theme: $fileName")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error opening preset theme asset: $fileName", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error listing theme assets", e)
        }
        _themePresets.value = themes
    }

    fun loadImportedThemes(application: Application) {
        val themeDir = File(application.filesDir, "themes")
        if (!themeDir.exists()) {
            _importedThemes.value = emptyList()
            return
        }

        val themes = mutableListOf<TerminalTheme>()
        themeDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".toml")) {
                val themeName = file.name.substringBeforeLast(".")
                try {
                    file.inputStream().use { inputStream ->
                        AlacrittyThemeParser.parse(inputStream, themeName)?.let {
                            themes.add(it.copy(isPreset = false))
                        }
                            ?: run {
                                Log.e(TAG, "Failed to parse imported theme: ${file.name}")
                                themes.add(
                                    TerminalTheme(
                                        name = "$themeName$invalidSuffix",
                                        isPreset = false,
                                        isInvalid = true,
                                    )
                                )
                            }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error loading imported theme: ${file.name}", e)
                    themes.add(
                        TerminalTheme(
                            name = "$themeName$invalidSuffix",
                            isPreset = false,
                            isInvalid = true,
                        )
                    )
                }
            }
        }
        _importedThemes.value = themes
    }

    /**
     * Imports a theme from the given URI. Returns true if import was successful, false otherwise.
     */
    fun importTheme(application: Application, uri: Uri): Boolean {
        val themeDir = File(application.filesDir, "themes")
        if (!themeDir.exists()) {
            themeDir.mkdirs()
        }

        return try {
            val contentResolver = application.contentResolver
            val rawFileName = getFileName(application, uri) ?: "imported_theme.toml"
            val fileName = File(rawFileName).name
            val destFile = File(themeDir, fileName)

            if (!isSafePath(destFile, themeDir)) {
                return false
            }

            val tempFile = File.createTempFile("theme_import_", ".tmp", application.cacheDir)
            try {
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    Files.copy(inputStream, tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } ?: return false

                tempFile.inputStream().use { tempInputStream ->
                    val theme =
                        AlacrittyThemeParser.parse(
                            tempInputStream,
                            fileName.substringBeforeLast("."),
                        )
                    if (theme != null) {
                        Files.move(
                            tempFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )

                        val updatedTheme = theme.copy(isPreset = false)
                        _importedThemes.update { currentList ->
                            val newList = currentList.toMutableList()
                            newList.removeAll { it.name == updatedTheme.name }
                            newList.add(updatedTheme)
                            newList
                        }
                        true
                    } else {
                        Log.e(TAG, "Failed to parse theme for import from URI: $uri")
                        false
                    }
                }
            } finally {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error importing theme from URI: $uri", e)
            false
        }
    }

    private fun isSafePath(file: File, baseDir: File): Boolean {
        return try {
            file.canonicalPath.startsWith(baseDir.canonicalPath + File.separator)
        } catch (e: Exception) {
            false
        }
    }

    fun deleteImportedTheme(application: Application, theme: TerminalTheme) {
        val themeDir = File(application.filesDir, "themes")
        val fileName =
            if (theme.isInvalid) {
                theme.name.removeSuffix(invalidSuffix)
            } else {
                theme.name
            }
        val file = File(themeDir, "$fileName.toml")
        if (file.exists()) {
            file.delete()
            // Update the list without re-parsing everything
            _importedThemes.update { currentList -> currentList.filter { it.name != theme.name } }
        }
    }

    private fun getFileName(application: Application, uri: Uri): String? {
        if (uri.scheme == "content") {
            val cursor = application.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (index != -1) {
                        return it.getString(index)
                    }
                }
            }
        }
        return uri.path?.substringAfterLast('/')
    }

    fun getSelectedDarkTheme(): TerminalTheme {
        val name =
            sharedPref?.getString(KEY_SELECTED_DARK_THEME, defaultDarkName) ?: defaultDarkName
        return if (name == FOLLOW_LIGHT_NAME) FOLLOW_LIGHT
        else
            findThemeByName(name)
                ?: _themePresets.value.firstOrNull()
                ?: TerminalTheme(
                    name = defaultDarkName,
                    background = "#1d1f21",
                    foreground = "#c5c8c6",
                )
    }

    fun getSelectedLightTheme(): TerminalTheme {
        val name =
            sharedPref?.getString(KEY_SELECTED_LIGHT_THEME, defaultLightName) ?: defaultLightName
        return if (name == FOLLOW_DARK_NAME) FOLLOW_DARK
        else
            findThemeByName(name)
                ?: _themePresets.value.lastOrNull()
                ?: TerminalTheme(
                    name = defaultLightName,
                    background = "#ffffff",
                    foreground = "#000000",
                )
    }

    fun setSelectedDarkTheme(theme: TerminalTheme) {
        sharedPref?.edit { putString(KEY_SELECTED_DARK_THEME, theme.name) }
    }

    fun setSelectedLightTheme(theme: TerminalTheme) {
        sharedPref?.edit { putString(KEY_SELECTED_LIGHT_THEME, theme.name) }
    }

    fun isColorSwitchingEnabled(): Boolean {
        return sharedPref?.getBoolean(KEY_COLOR_SWITCHING_ENABLED, true) ?: true
    }

    fun setColorSwitchingEnabled(enabled: Boolean) {
        sharedPref?.edit { putBoolean(KEY_COLOR_SWITCHING_ENABLED, enabled) }
    }

    fun getSelectedPersistentTheme(): TerminalTheme {
        val name =
            sharedPref?.getString(KEY_SELECTED_PERSISTENT_THEME, defaultDarkName) ?: defaultDarkName
        return findThemeByName(name)
            ?: _themePresets.value.firstOrNull()
            ?: TerminalTheme(name = defaultDarkName, background = "#1d1f21", foreground = "#c5c8c6")
    }

    fun setSelectedPersistentTheme(theme: TerminalTheme) {
        sharedPref?.edit { putString(KEY_SELECTED_PERSISTENT_THEME, theme.name) }
    }

    fun findThemeByName(name: String): TerminalTheme? {
        if (name == FOLLOW_LIGHT_NAME) return FOLLOW_LIGHT
        if (name == FOLLOW_DARK_NAME) return FOLLOW_DARK
        return _themePresets.value.find { it.name == name }
            ?: _importedThemes.value.find { it.name == name }
    }

    fun registerPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        sharedPref?.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        sharedPref?.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
