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
package com.android.virtualization.koiterminal.new2.ui

import android.app.Activity
import android.content.Intent
import android.text.format.Formatter
import android.view.ContextThemeWrapper
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.settingslib.widget.theme.illustration.R as IllustrationThemeR
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.ImageArchive
import com.android.virtualization.koiterminal.new2.core.InstallState
import com.android.virtualization.koiterminal.new2.ui.main.InstallViewModel

val TUTORIAL_LINK_URL = "https://github.com/outlawsanzhang/koiTerminal#how-to-use"

@Composable
fun InstallScreen(snackbarHostState: SnackbarHostState, viewModel: InstallViewModel = viewModel()) {
    val context = LocalContext.current
    val state by viewModel.installState.collectAsStateWithLifecycle()
    val wifiOnly by viewModel.wifiOnly.collectAsStateWithLifecycle()
    val isUpgrade by viewModel.isUpgrade.collectAsStateWithLifecycle()
    val totalImageSizeBytes by viewModel.totalImageSizeBytes.collectAsStateWithLifecycle()
    val showWifiOnly = viewModel.isMobileNetworkSupported

    var showCancelDialog by remember { mutableStateOf(false) }

    InstallErrorHandler(snackbarHostState, viewModel)

    if (showCancelDialog) {
        InstallCancelDialog(
            onConfirm = {
                showCancelDialog = false
                viewModel.cancelInstallVm()
            },
            onDismiss = { showCancelDialog = false },
        )
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier.widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .heightIn(min = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            InstallScreenHeader(
                totalSizeBytes = totalImageSizeBytes,
                showDescription = !viewModel.autoInstall && !state.isStarted(),
                isUpgrade = isUpgrade,
            )

            Spacer(modifier = Modifier.height(32.dp))

            if (!state.isStarted() && !viewModel.autoInstall) {
                InstallScreenButtons(
                    wifiOnly = wifiOnly,
                    isUpgrade = isUpgrade,
                    showWifiOnly = showWifiOnly,
                    onWifiOnlyChange = { viewModel.setWifiOnly(it) },
                    onInstall = { if (ImageArchive.isLocalImage()) { if (isUpgrade) viewModel.upgradeVm() else viewModel.installVm() } },
                    onTutorial = {
                        // Using Sharesheet
                        val sendIntent: Intent = Intent().apply {
                            action = Intent.ACTION_SEND
                            putExtra(Intent.EXTRA_TEXT, TUTORIAL_LINK_URL)
                            type = "text/plain"
                        }
                        val shareIntent = Intent.createChooser(sendIntent, null)
                        context.startActivity(shareIntent)
                    },
                )
            } else if (state.isStarted()) {
                InstallScreenProgress(
                    state = state,
                    wifiOnly = wifiOnly,
                    showWifiOnly = showWifiOnly,
                    autoInstall = viewModel.autoInstall,
                    onWifiOnlyChange = { viewModel.setWifiOnly(it) },
                    totalSizeBytes = totalImageSizeBytes,
                    onCancel = { showCancelDialog = true },
                )
            }
        }
    }
}

@Composable
private fun InstallScreenHeader(
    totalSizeBytes: Long,
    showDescription: Boolean,
    isUpgrade: Boolean,
) {
    val context = LocalContext.current
    val formattedSize = Formatter.formatFileSize(context, totalSizeBytes)

    val themedContext =
        remember(context) {
            ContextThemeWrapper(context, IllustrationThemeR.style.IllustrationTheme)
        }

    CompositionLocalProvider(LocalContext provides themedContext) {
        Image(
            painter = painterResource(R.drawable.illo_terminal_installdata),
            contentDescription = null,
            modifier = Modifier.size(160.dp),
        )
    }

    if (showDescription) {
        Spacer(modifier = Modifier.height(24.dp))
        val desc =
            if (isUpgrade) {
                stringResource(R.string.upgrade_desc_nobackup)
            } else {
                stringResource(R.string.local_installer_desc_text_format)
            }
        Text(
            text = desc,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun InstallScreenButtons(
    wifiOnly: Boolean,
    isUpgrade: Boolean,
    showWifiOnly: Boolean,
    onWifiOnlyChange: (Boolean) -> Unit,
    onInstall: () -> Unit,
    onTutorial: () -> Unit,
) {
    if (false) { // no WiFi-only option for local
        Card(
            colors =
                CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        ) {
            WifiOnlySwitch(
                wifiOnly = wifiOnly,
                onCheckedChange = onWifiOnlyChange,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }

        Spacer(modifier = Modifier.height(32.dp))
    }

    if (isUpgrade) {
    Button(
        onClick = onInstall,
        modifier = Modifier.wrapContentWidth().height(48.dp),
        contentPadding = PaddingValues(horizontal = 32.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
    ) {
        val textResId = R.string.upgrade_btn_upgrade
        Text(text = stringResource(textResId), style = MaterialTheme.typography.labelLarge)
    }

    Spacer(modifier = Modifier.height(16.dp))
    } // otherwise it automatically installs.

    Button(
        onClick = onTutorial,
        modifier = Modifier.wrapContentWidth().height(48.dp),
        contentPadding = PaddingValues(horizontal = 32.dp),
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.secondary,
                contentColor = MaterialTheme.colorScheme.onSecondary,
            ),
    ) {
        val textResId = R.string.installer_tutorial_button_enabled_text
        Text(text = stringResource(textResId), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun InstallScreenProgress(
    state: InstallState,
    wifiOnly: Boolean,
    showWifiOnly: Boolean,
    autoInstall: Boolean,
    onWifiOnlyChange: (Boolean) -> Unit,
    totalSizeBytes: Long,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val formattedSize = Formatter.formatFileSize(context, totalSizeBytes)

    val currentBytesFlow: kotlinx.coroutines.flow.StateFlow<Long>?
    val progressColor: Color
    var message: String?

    if (state is InstallState.Installing) {
        currentBytesFlow = state.progress
        progressColor = MaterialTheme.colorScheme.primary
        message = if (state.onWifi) null else stringResource(R.string.installer_msg_mobile_data)
    } else if (state is InstallState.InstallSuspended) {
        currentBytesFlow = state.progress
        progressColor = Color.Gray
        message = stringResource(R.string.installer_msg_waiting_network)
    } else {
        currentBytesFlow = null
        progressColor = Color.Transparent
        message = null
    }

    if (autoInstall) {
        message = "Auto installing from /sdcard/linux"
    }

    if (currentBytesFlow != null) {
        val currentBytes by currentBytesFlow.collectAsStateWithLifecycle()
        val progress = if (totalSizeBytes > 0) currentBytes.toFloat() / totalSizeBytes else 0f
        val formattedCurrent = Formatter.formatFileSize(context, currentBytes)

        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LinearWavyProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                color = progressColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "$formattedCurrent / $formattedSize",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (message != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = message!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        if (false) { // no WiFi-only option for local
            Spacer(modifier = Modifier.height(16.dp))
            Card(
                colors =
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                WifiOnlySwitch(
                    wifiOnly = wifiOnly,
                    onCheckedChange = onWifiOnlyChange,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }
        }
    }

    if (!autoInstall) {
        Spacer(modifier = Modifier.height(32.dp))
        Button(
            onClick = onCancel,
            modifier = Modifier.wrapContentWidth().height(48.dp),
            contentPadding = PaddingValues(horizontal = 32.dp),
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
        ) {
            Text(
                text = stringResource(R.string.installer_btn_cancel),
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun InstallCancelDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.installer_dlg_title_cancel_install)) },
        text = { Text(stringResource(R.string.installer_dlg_message_cancel_install)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.installer_dlg_btn_cancel_install))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.installer_dlg_btn_continue_install))
            }
        },
    )
}

@Composable
fun InstallErrorHandler(snackbarHostState: SnackbarHostState, viewModel: InstallViewModel) {
    val context = LocalContext.current
    val activity = context as Activity

    LaunchedEffect(viewModel.uiEvents) {
        viewModel.uiEvents.collect { event ->
            when (event) {
                is InstallViewModel.InstallUiEvent.ShowSnackbar -> {
                    val actionLabel =
                        if (event.actionLabelId != 0) activity.getString(event.actionLabelId)
                        else null
                    val result =
                        snackbarHostState.showSnackbar(
                            message = activity.getString(event.messageId),
                            actionLabel = actionLabel,
                            duration = SnackbarDuration.Indefinite,
                        )
                    if (result == SnackbarResult.ActionPerformed) {
                        viewModel.performAction(activity, event)
                    }
                }
            }
        }
    }
}

@Composable
fun WifiOnlySwitch(
    wifiOnly: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().clickable { onCheckedChange(!wifiOnly) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.installer_chkbox_wifi_only),
            style = MaterialTheme.typography.bodyMedium,
        )
        Switch(
            checked = wifiOnly,
            onCheckedChange = onCheckedChange,
            colors =
                SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
        )
    }
}
