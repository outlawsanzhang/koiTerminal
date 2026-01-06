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

import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.*
import com.android.virtualization.koiterminal.new2.ui.main.ShortcutViewModel

@Composable
fun ShortcutSettingsPage(shortcutViewModel: ShortcutViewModel = viewModel()) {
    val entries by shortcutViewModel.entries.collectAsState()

    var configDialogEntry by remember { mutableStateOf<ShortcutEntry?>(null) }
    var activeSnifferAction by remember { mutableStateOf<ShortcutAction?>(null) }
    var activeCollision by remember { mutableStateOf<Pair<ShortcutAction, KeyCombination>?>(null) }
    var showReservedWarning by remember {
        mutableStateOf<Pair<ShortcutAction, KeyCombination>?>(null)
    }

    if (configDialogEntry != null) {
        val entry = configDialogEntry!!
        ShortcutConfigDialog(
            entry = entry,
            onDismiss = { configDialogEntry = null },
            onModeSelected = { mode ->
                shortcutViewModel.updateMode(entry.action, mode)
                configDialogEntry = null
            },
            onOpenCustomSniffer = {
                configDialogEntry = null
                activeSnifferAction = entry.action
            },
        )
    }

    if (activeSnifferAction != null) {
        val action = activeSnifferAction!!
        ShortcutCustomKeyDialog(
            action = action,
            onDismiss = { activeSnifferAction = null },
            onKeyDetected = { combo ->
                activeSnifferAction = null
                if (ShortcutManager.isReservedKey(combo)) {
                    showReservedWarning = action to combo
                } else {
                    val collisions = shortcutViewModel.checkCollision(combo, excludeAction = action)
                    if (collisions.isNotEmpty()) {
                        activeCollision = action to combo
                    } else {
                        shortcutViewModel.updateCustomKey(action, combo)
                    }
                }
            },
        )
    }

    if (showReservedWarning != null) {
        val (action, combo) = showReservedWarning!!
        AlertDialog(
            onDismissRequest = { showReservedWarning = null },
            title = { Text(stringResource(R.string.shortcut_reserved_dialog_title)) },
            text = { Text(stringResource(R.string.shortcut_reserved_dialog_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReservedWarning = null
                        val collisions =
                            shortcutViewModel.checkCollision(combo, excludeAction = action)
                        if (collisions.isNotEmpty()) {
                            activeCollision = action to combo
                        } else {
                            shortcutViewModel.updateCustomKey(action, combo)
                        }
                    }
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showReservedWarning = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (activeCollision != null) {
        val (action, combo) = activeCollision!!
        val context = LocalContext.current
        val collisions = shortcutViewModel.checkCollision(combo, excludeAction = action)
        val collisionNames = collisions.joinToString(", ") { context.getString(it.resId) }
        AlertDialog(
            onDismissRequest = { activeCollision = null },
            title = { Text(stringResource(R.string.shortcut_collision_dialog_title)) },
            text = {
                Text(stringResource(R.string.shortcut_collision_dialog_message, collisionNames))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        shortcutViewModel.overwriteKey(action, combo)
                        activeCollision = null
                    }
                ) {
                    Text(stringResource(R.string.shortcut_collision_btn_overwrite))
                }
            },
            dismissButton = {
                TextButton(onClick = { activeCollision = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                SettingsCard {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        entries.forEachIndexed { index, entry ->
                            ShortcutEntryItem(
                                entry = entry,
                                onToggleEnabled = { enabled ->
                                    if (enabled) {
                                        val combo =
                                            if (entry.mode == ShortcutMode.CUSTOM) entry.customKey
                                            else entry.action.defaultKey
                                        if (combo != null) {
                                            val collisions =
                                                shortcutViewModel.checkCollision(
                                                    combo,
                                                    excludeAction = entry.action,
                                                )
                                            if (collisions.isNotEmpty()) {
                                                activeCollision = entry.action to combo
                                                return@ShortcutEntryItem
                                            }
                                        }
                                        val newMode =
                                            if (entry.customKey != null) ShortcutMode.CUSTOM
                                            else ShortcutMode.DEFAULT
                                        shortcutViewModel.updateMode(entry.action, newMode)
                                    } else {
                                        shortcutViewModel.updateMode(
                                            entry.action,
                                            ShortcutMode.DISABLED,
                                        )
                                    }
                                },
                                onOpenSettings = { configDialogEntry = entry },
                            )
                            if (index < entries.lastIndex) {
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ShortcutEntryItem(
    entry: ShortcutEntry,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val isEnabled = entry.mode != ShortcutMode.DISABLED
    val comboToShow =
        if (entry.mode == ShortcutMode.CUSTOM) entry.customKey else entry.action.defaultKey
    val comboString = comboToShow?.toString() ?: ""

    SettingsListItem(
        headlineContent = {
            Text(
                text = stringResource(entry.action.resId),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        supportingContent = {
            Text(
                text = comboString,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                color =
                    if (isEnabled) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
            )
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Switch(checked = isEnabled, onCheckedChange = onToggleEnabled)
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = stringResource(R.string.settings_title),
                    )
                }
            }
        },
    )
}

@Composable
fun ShortcutConfigDialog(
    entry: ShortcutEntry,
    onDismiss: () -> Unit,
    onModeSelected: (ShortcutMode) -> Unit,
    onOpenCustomSniffer: () -> Unit,
) {
    var selectedMode by remember { mutableStateOf(entry.mode) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(entry.action.resId)) },
        text = {
            Column(Modifier.selectableGroup()) {
                Text(
                    stringResource(R.string.shortcut_config_dialog_tip),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )

                // Default option
                Row(
                    Modifier.fillMaxWidth()
                        .height(56.dp)
                        .selectable(
                            selected = (selectedMode == ShortcutMode.DEFAULT),
                            onClick = { selectedMode = ShortcutMode.DEFAULT },
                            role = Role.RadioButton,
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = (selectedMode == ShortcutMode.DEFAULT), onClick = null)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(
                            stringResource(R.string.shortcut_mode_default),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            entry.action.defaultKey?.toString() ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Custom option
                Row(
                    Modifier.fillMaxWidth()
                        .height(56.dp)
                        .selectable(
                            selected = (selectedMode == ShortcutMode.CUSTOM),
                            onClick = {
                                selectedMode = ShortcutMode.CUSTOM
                                onOpenCustomSniffer()
                            },
                            role = Role.RadioButton,
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = (selectedMode == ShortcutMode.CUSTOM), onClick = null)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.shortcut_mode_custom),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            if (entry.customKey != null)
                                "${entry.customKey} ${stringResource(R.string.shortcut_custom_key_change_hint)}"
                            else stringResource(R.string.shortcut_custom_key_set_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onOpenCustomSniffer),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onModeSelected(selectedMode) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
fun ShortcutCustomKeyDialog(
    action: ShortcutAction,
    onDismiss: () -> Unit,
    onKeyDetected: (KeyCombination) -> Unit,
) {
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            modifier =
                Modifier.fillMaxWidth()
                    .padding(16.dp)
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                            // Avoid trigger only by plain modifier keys
                            val native = event.nativeKeyEvent
                            if (
                                native.keyCode != KeyEvent.KEYCODE_CTRL_LEFT &&
                                    native.keyCode != KeyEvent.KEYCODE_CTRL_RIGHT &&
                                    native.keyCode != KeyEvent.KEYCODE_SHIFT_LEFT &&
                                    native.keyCode != KeyEvent.KEYCODE_SHIFT_RIGHT &&
                                    native.keyCode != KeyEvent.KEYCODE_ALT_LEFT &&
                                    native.keyCode != KeyEvent.KEYCODE_ALT_RIGHT
                            ) {

                                val combo = KeyCombination.fromKeyEvent(native)
                                onKeyDetected(combo)
                                return@onPreviewKeyEvent true
                            }
                        }
                        true
                    },
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = stringResource(R.string.shortcut_custom_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = stringResource(R.string.shortcut_custom_dialog_hint),
                    style = MaterialTheme.typography.bodyMedium,
                )
                CircularProgressIndicator(modifier = Modifier.padding(16.dp))
                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
            }
        }
    }
}
