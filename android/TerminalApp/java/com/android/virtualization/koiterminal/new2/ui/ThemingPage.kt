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
package com.android.virtualization.koiterminal.new2.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.TerminalTheme
import com.android.virtualization.koiterminal.new2.ui.main.MainViewModel
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import com.android.virtualization.koiterminal.new2.ui.main.ThemeViewModel
import kotlinx.coroutines.launch

@Composable
fun ThemingPage(
    snackbarHostState: SnackbarHostState,
    themeViewModel: ThemeViewModel = viewModel(),
    settingsViewModel: SettingsViewModel = viewModel(),
) {
    val allThemes by themeViewModel.allThemes.collectAsStateWithLifecycle()
    val isColorSwitchingEnabled by
        themeViewModel.isColorSwitchingEnabled.collectAsStateWithLifecycle()
    val selectedDarkTheme by themeViewModel.selectedDarkTheme.collectAsStateWithLifecycle()
    val selectedLightTheme by themeViewModel.selectedLightTheme.collectAsStateWithLifecycle()
    val selectedPersistentTheme by
        themeViewModel.selectedPersistentTheme.collectAsStateWithLifecycle()
    val fontSize by settingsViewModel.fontSize.collectAsStateWithLifecycle()
    val fontFamily by settingsViewModel.fontFamily.collectAsStateWithLifecycle()
    val importedFonts by settingsViewModel.importedFonts.collectAsStateWithLifecycle()
    val previewFontState by settingsViewModel.previewFontState.collectAsStateWithLifecycle()
    val previewFontFamily =
        remember(previewFontState) {
            if (previewFontState.name == SettingsViewModel.DEFAULT_FONT_FAMILY) {
                FontFamily.Monospace
            } else if (previewFontState.typeface != null) {
                FontFamily(previewFontState.typeface!!)
            } else {
                FontFamily.Default
            }
        }

    val context = LocalContext.current
    val activity =
        remember(context) {
            var currentContext = context
            while (currentContext is ContextWrapper) {
                if (currentContext is Activity) break
                currentContext = currentContext.baseContext
            }
            currentContext as? Activity
        }
    val mainViewModel: MainViewModel? = activity?.let {
        viewModel(viewModelStoreOwner = it as androidx.lifecycle.ViewModelStoreOwner)
    }

    var showDarkDialog by rememberSaveable { mutableStateOf(false) }
    var showLightDialog by rememberSaveable { mutableStateOf(false) }
    var showPersistentDialog by rememberSaveable { mutableStateOf(false) }
    var showFontDialog by rememberSaveable { mutableStateOf(false) }

    val fontPickerLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
            onResult = { uri -> uri?.let { settingsViewModel.importFont(it) } },
        )

    val themePickerLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
            onResult = { uri -> uri?.let { themeViewModel.importTheme(it) } },
        )

    LaunchedEffect(Unit) {
        launch {
            themeViewModel.errorEvent.collect { message -> snackbarHostState.showSnackbar(message) }
        }
        launch {
            settingsViewModel.errorEvent.collect { message ->
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    if (showDarkDialog) {
        ThemeSelectionDialog(
            title = stringResource(R.string.settings_theming_dark_title),
            themes = allThemes,
            selectedTheme = selectedDarkTheme,
            onThemeSelected = { themeViewModel.setSelectedDarkTheme(it) },
            onDismissRequest = { showDarkDialog = false },
            onDeleteTheme = { themeViewModel.deleteImportedTheme(it) },
        )
    }

    if (showLightDialog) {
        ThemeSelectionDialog(
            title = stringResource(R.string.settings_theming_light_title),
            themes = allThemes,
            selectedTheme = selectedLightTheme,
            onThemeSelected = { themeViewModel.setSelectedLightTheme(it) },
            onDismissRequest = { showLightDialog = false },
            onDeleteTheme = { themeViewModel.deleteImportedTheme(it) },
        )
    }

    if (showPersistentDialog) {
        ThemeSelectionDialog(
            title = stringResource(R.string.settings_color_scheme_title),
            themes = allThemes,
            selectedTheme = selectedPersistentTheme,
            onThemeSelected = { themeViewModel.setSelectedPersistentTheme(it) },
            onDismissRequest = { showPersistentDialog = false },
            onDeleteTheme = { themeViewModel.deleteImportedTheme(it) },
        )
    }

    if (showFontDialog) {
        FontSelectionDialog(
            title = stringResource(R.string.settings_font_family_dialog_title),
            selectedFont = fontFamily,
            importedFonts = importedFonts,
            previewFontFamily = previewFontFamily,
            onFontChoiceChanged = { settingsViewModel.updatePreviewFont(it) },
            onFontSelected = { settingsViewModel.setFontFamily(it) },
            onFontDeleted = { settingsViewModel.deleteFont(it) },
            onDismissRequest = { showFontDialog = false },
            onImportFontClick = {
                fontPickerLauncher.launch(
                    arrayOf(
                        "application/x-font-ttf",
                        "application/x-font-opentype",
                        "font/ttf",
                        "font/otf",
                        "font/woff",
                        "font/woff2",
                        "application/octet-stream", // fallback for SAF matching
                    )
                )
            },
        )
    }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text(
            text = stringResource(R.string.settings_color_scheme_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
        )

        SettingsCard {
            Column {
                SettingsListItem(
                    headlineContent = {
                        Text(stringResource(R.string.settings_theming_color_switching_title))
                    },
                    trailingContent = {
                        Switch(
                            checked = isColorSwitchingEnabled,
                            onCheckedChange = { themeViewModel.setColorSwitchingEnabled(it) },
                        )
                    },
                    modifier =
                        Modifier.clickable {
                            themeViewModel.setColorSwitchingEnabled(!isColorSwitchingEnabled)
                        },
                )

                if (isColorSwitchingEnabled) {
                    HorizontalDivider()
                    SettingsListItem(
                        headlineContent = {
                            Text(stringResource(R.string.settings_theming_light_title))
                        },
                        supportingContent = { Text(selectedLightTheme.name) },
                        modifier = Modifier.clickable { showLightDialog = true },
                    )
                    HorizontalDivider()
                    SettingsListItem(
                        headlineContent = {
                            Text(stringResource(R.string.settings_theming_dark_title))
                        },
                        supportingContent = { Text(selectedDarkTheme.name) },
                        modifier = Modifier.clickable { showDarkDialog = true },
                    )
                } else {
                    HorizontalDivider()
                    SettingsListItem(
                        headlineContent = {
                            Text(stringResource(R.string.settings_color_scheme_title))
                        },
                        supportingContent = { Text(selectedPersistentTheme.name) },
                        modifier = Modifier.clickable { showPersistentDialog = true },
                    )
                }
            }
        }

        FilledTonalButton(
            onClick = {
                themePickerLauncher.launch(
                    arrayOf("text/plain", "application/octet-stream", "application/toml")
                )
            },
            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 16.dp),
        ) {
            Icon(imageVector = Icons.Default.Add, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.settings_theming_import))
        }

        Text(
            text = stringResource(R.string.settings_theming_download_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )

        FilledTonalButton(
            onClick = {
                val intent = Intent(Intent.ACTION_VIEW, "https://terminalcolors.com/".toUri())
                activity?.startActivity(intent)
            },
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 16.dp),
        ) {
            Icon(imageVector = Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.settings_theming_btn_download))
        }

        Text(
            text = stringResource(R.string.settings_font_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
        )

        SettingsCard {
            Column {
                SettingsListItem(
                    headlineContent = { Text(stringResource(R.string.settings_font_family_title)) },
                    supportingContent = {
                        Text(
                            if (fontFamily == SettingsViewModel.DEFAULT_FONT_FAMILY)
                                stringResource(R.string.settings_font_family_default)
                            else fontFamily
                        )
                    },
                    modifier = Modifier.clickable { showFontDialog = true },
                )
                HorizontalDivider()
                SettingsListItem(
                    headlineContent = { Text(stringResource(R.string.settings_font_size_title)) },
                    supportingContent = { Text(fontSize.toString()) },
                    modifier = Modifier.clickable { mainViewModel?.startFontAdjustMode() },
                )
            }
        }
    }
}

@Composable
fun ThemeSelectionDialog(
    title: String,
    themes: List<TerminalTheme>,
    selectedTheme: TerminalTheme,
    onThemeSelected: (TerminalTheme) -> Unit,
    onDismissRequest: () -> Unit,
    onDeleteTheme: (TerminalTheme) -> Unit,
) {
    var tempTheme by remember { mutableStateOf(selectedTheme) }
    var themeToDelete by remember { mutableStateOf<TerminalTheme?>(null) }

    if (themeToDelete != null) {
        DeleteThemeDialog(
            theme = themeToDelete!!,
            onDismissRequest = { themeToDelete = null },
            onConfirm = {
                if (tempTheme == themeToDelete) {
                    tempTheme = themes.firstOrNull { it != themeToDelete } ?: selectedTheme
                }
                onDeleteTheme(themeToDelete!!)
                themeToDelete = null
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(title) },
        text = {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                items(themes) { theme ->
                    val isInvalid = theme.isInvalid
                    val displayName =
                        if (isInvalid) {
                            "${theme.name}${stringResource(R.string.settings_theming_suffix_invalid)}"
                        } else {
                            theme.name
                        }

                    ListItem(
                        headlineContent = {
                            Text(
                                text = displayName,
                                textDecoration =
                                    if (isInvalid) TextDecoration.LineThrough else null,
                                color =
                                    if (isInvalid) MaterialTheme.colorScheme.error
                                    else Color.Unspecified,
                            )
                        },
                        leadingContent = {
                            RadioButton(
                                selected = tempTheme == theme,
                                onClick = null,
                                enabled = !isInvalid,
                            )
                        },
                        trailingContent = {
                            if (!theme.isPreset) {
                                IconButton(onClick = { themeToDelete = theme }) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription =
                                            stringResource(
                                                R.string.settings_theming_btn_delete_desc,
                                                theme.name,
                                            ),
                                    )
                                }
                            }
                        },
                        colors =
                            ListItemDefaults.colors(
                                containerColor = Color.Transparent,
                                headlineColor =
                                    if (isInvalid) MaterialTheme.colorScheme.error
                                    else Color.Unspecified,
                            ),
                        modifier =
                            if (isInvalid) Modifier else Modifier.clickable { tempTheme = theme },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onThemeSelected(tempTheme)
                    onDismissRequest()
                }
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
fun DeleteThemeDialog(theme: TerminalTheme, onDismissRequest: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.settings_theming_dlg_delete_title)) },
        text = { Text(stringResource(R.string.settings_theming_dlg_delete_message, theme.name)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

// FontSizeDialog was removed and moved to MainScreen for overlay preview.

@Composable
fun FontSelectionDialog(
    title: String,
    selectedFont: String,
    importedFonts: List<String>,
    previewFontFamily: FontFamily,
    onFontChoiceChanged: (String) -> Unit,
    onFontSelected: (String) -> Unit,
    onFontDeleted: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onImportFontClick: () -> Unit,
) {
    var fontChoice by rememberSaveable { mutableStateOf(selectedFont) }
    LaunchedEffect(fontChoice) { onFontChoiceChanged(fontChoice) }
    val predefinedFonts = remember { listOf(SettingsViewModel.DEFAULT_FONT_FAMILY) }
    val allFonts =
        remember(importedFonts) {
            predefinedFonts + importedFonts.filter { !predefinedFonts.contains(it) }
        }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_font_family_preview_text),
                        fontFamily = previewFontFamily,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                    items(allFonts) { font ->
                        ListItem(
                            headlineContent = {
                                Text(
                                    if (font == SettingsViewModel.DEFAULT_FONT_FAMILY)
                                        stringResource(R.string.settings_font_family_default)
                                    else font
                                )
                            },
                            leadingContent = {
                                RadioButton(selected = fontChoice == font, onClick = null)
                            },
                            trailingContent =
                                if (font != SettingsViewModel.DEFAULT_FONT_FAMILY) {
                                    {
                                        IconButton(
                                            onClick = {
                                                if (fontChoice == font) {
                                                    fontChoice =
                                                        SettingsViewModel.DEFAULT_FONT_FAMILY
                                                }
                                                onFontDeleted(font)
                                            }
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription =
                                                    stringResource(
                                                        R.string.settings_font_family_delete
                                                    ),
                                            )
                                        }
                                    }
                                } else null,
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { fontChoice = font },
                        )
                    }
                    item {
                        HorizontalDivider()
                        ListItem(
                            headlineContent = {
                                Text(stringResource(R.string.settings_font_family_import))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.settings_font_family_import_guide))
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { onImportFontClick() },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onFontSelected(fontChoice)
                    onDismissRequest()
                }
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}
