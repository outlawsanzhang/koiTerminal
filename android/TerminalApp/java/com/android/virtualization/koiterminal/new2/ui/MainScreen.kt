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
import android.app.ActivityManager
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.util.Log
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isCaptionBarVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.debian.aidl.IkoiService
import com.android.virtualization.koiterminal.Application
import com.android.virtualization.koiterminal.BetterBugLauncher
import com.android.virtualization.koiterminal.InstalledImage
import com.android.virtualization.koiterminal.KoiService
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.core.InstallState
import com.android.virtualization.koiterminal.new2.core.Installer
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.ui.main.DisplayState
import com.android.virtualization.koiterminal.new2.ui.main.MainUiState
import com.android.virtualization.koiterminal.new2.ui.main.MainViewModel
import com.android.virtualization.koiterminal.new2.ui.main.SettingsTabInfo
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import com.android.virtualization.koiterminal.new2.ui.main.TerminalTabInfo
import com.android.virtualization.koiterminal.new2.ui.main.ThemeViewModel
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val installState by Installer.installState.collectAsStateWithLifecycle()
    val showSettings by viewModel.showSettings.collectAsStateWithLifecycle()
    val showGlobalForwardingDialog by
        viewModel.showGlobalForwardingDialog.collectAsStateWithLifecycle()
    val showUrlForwardingOnboardingDialog by
        viewModel.showUrlForwardingOnboardingDialog.collectAsStateWithLifecycle()
    val isFontAdjustMode by viewModel.isFontAdjustMode.collectAsStateWithLifecycle()
    val showIfInstallerError by Installer.showIfError.collectAsStateWithLifecycle()
    val showIfError by viewModel.showIfError.collectAsStateWithLifecycle()
    val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()
    val hasMandatoryPermissions by viewModel.hasMandatoryPermissions.collectAsStateWithLifecycle()

    if (showGlobalForwardingDialog) {
        GlobalForwardingDialog(viewModel = viewModel)
    }

    if (showUrlForwardingOnboardingDialog) {
        UrlForwardingOnboardingDialog(viewModel = viewModel)
    }

    val showExitVmDialog by viewModel.showExitVmDialog.collectAsStateWithLifecycle()
    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val terminalTabs = remember(tabs) { tabs.filterIsInstance<TerminalTabInfo>() }

    val suppressExitVmDialog by viewModel.suppressExitVmDialog.collectAsStateWithLifecycle()
    if (showExitVmDialog) {
        ExitVmConfirmationDialog(
            onConfirm = { viewModel.confirmExitVm() },
            onDismiss = { viewModel.cancelExitVm() },
            suppressDialog = suppressExitVmDialog,
            onSuppressDialogChange = { viewModel.setSuppressExitVmDialog(it) },
        )
    }

    BackHandler(
        enabled =
            terminalTabs.size == 1 &&
                !showSettings &&
                !showGlobalForwardingDialog &&
                !showUrlForwardingOnboardingDialog
    ) {
        viewModel.closeTab(terminalTabs.first().id)
    }

    val isRebootLoopDetected by viewModel.isRebootLoopDetected.collectAsStateWithLifecycle()

    var lastValidState by remember { mutableStateOf<MainUiState>(MainUiState.Ready) }
    // Preserve previous valid UI state (such as Running) when a reboot loop resets UI state to
    // Ready,
    // so the tab bar and screen structure remain accessible instead of showing a blank screen.
    val isReadyDuringRebootLoop = isRebootLoopDetected && uiState is MainUiState.Ready
    if (uiState !is MainUiState.Error && !isReadyDuringRebootLoop) {
        lastValidState = uiState
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val activity = context as Activity
    val settingsViewModel: SettingsViewModel =
        viewModel(viewModelStoreOwner = activity as androidx.lifecycle.ViewModelStoreOwner)
    val configuration = LocalConfiguration.current
    val isLargeScreen = configuration.screenWidthDp >= 600 && configuration.screenHeightDp >= 600
    val isFreeformWindow =
        configuration.windowConfiguration.windowingMode == WINDOWING_MODE_FREEFORM

    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    // Handle snackbar messages from MainViewModel, such as theme import errors via
    // external Intents. This is necessary because these events are processed in
    // MainViewModel before any specific settings UI is shown.
    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearSnackbarMessage()
        }
    }

    PermissionChecker(viewModel)

    LaunchedEffect(Unit) {
        viewModel.errorEvent.collect { handler ->
            handleError(activity, snackbarHostState, handler, viewModel, settingsViewModel)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.uiState.collect { state ->
            when (state) {
                is MainUiState.Ready -> {
                    if (!isRebootLoopDetected) {
                        snackbarHostState.currentSnackbarData?.dismiss()
                    }
                }
                is MainUiState.Stopped -> activity.finishAndRemoveTask()
                else -> {}
            }
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(hostState = snackbarHostState) }) { innerPadding ->
        val currentUiState = lastValidState
        val isRunning = currentUiState is MainUiState.Running
        val layoutDirection = LocalLayoutDirection.current
        val padding =
            when {
                isFullscreen -> PaddingValues(0.dp)
                isRunning ->
                    PaddingValues(
                        start = innerPadding.calculateStartPadding(layoutDirection),
                        end = innerPadding.calculateEndPadding(layoutDirection),
                        bottom = innerPadding.calculateBottomPadding(),
                        top = 0.dp,
                    )
                else -> innerPadding
            }
        Log.d("MainScreen", "Composing. uiState=$uiState, lastValidState=$lastValidState, isRunning=$isRunning, installState=$installState, showIfError=$showIfError, showIfInstallerError=$showIfInstallerError, isFullscreen=$isFullscreen")

        Box(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                val installStateNow = installState
                val uiStateNow = uiState
                if (!hasMandatoryPermissions) {
                    PermissionScreen(viewModel = viewModel)
                } else if (installState !is InstallState.Installed) {
                    InstallScreen(snackbarHostState = snackbarHostState)
                } else if (installStateNow is InstallState.Error && showIfInstallerError) {
                    ErrorScreen(
                        error = installStateNow.cause,
                        onDismiss = { Installer.setShowIfError(false) },
                        onReset = { Installer.initialize(context) },
                    )
                } else if (uiStateNow is MainUiState.Error && showIfError) {
                    ErrorScreen(
                        error = (uiStateNow.handler as MainUiState.ErrorHandler.ReportBug).error,
                        onDismiss = { viewModel.setShowIfError(false) },
                        onReset = {
                            Installer.initialize(context)
                            viewModel.restartVm()
                        },
                    )
                } else
                    when (val state = lastValidState) {
                        is MainUiState.Ready -> {
                            // VM will soon be booting
                            LaunchedEffect(lastValidState) {
                                // ... unless it is stuck
                                delay(2000)
                                if (uiState is MainUiState.Ready) {
                                    Log.d("MainScreen", "UI stuck in MainUiState.Ready for 2 seconds. Reinitializing Installer.")
                                    Installer.initialize(context)
                                }
                            }
                        }
                        is MainUiState.Stopped -> {
                            // Activity will finish
                        }
                        is MainUiState.Booting -> BootingScreen()
                        is MainUiState.Running -> RunningScreen(state, viewModel, isFreeformWindow)
                        is MainUiState.Stopping -> BootingScreen() // TODO: show the shutdown screen
                        else -> {}
                    }
            }

            if (!isFreeformWindow) {
                AnimatedVisibility(
                    visible = showSettings && !isFontAdjustMode,
                    enter = slideInHorizontally(initialOffsetX = { it }),
                    exit = slideOutHorizontally(targetOffsetX = { it }),
                ) {
                    SettingsScreen(onBack = { viewModel.setShowSettings(false) })
                }
            }

            if (isFontAdjustMode) {
                FontAdjustOverlay(viewModel = viewModel, settingsViewModel = settingsViewModel)
            }
        }
    }
}

@Composable
fun BootingScreen() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RunningScreen(state: MainUiState.Running, viewModel: MainViewModel, isFreeformWindow: Boolean) {
    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val tabBarState by viewModel.tabBarState.collectAsStateWithLifecycle()
    val selectedTabId by viewModel.selectedTabId.collectAsStateWithLifecycle()
    val displayState by viewModel.displayState.collectAsStateWithLifecycle()
    val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()
    val useVirtioConsole by VmController.useVirtioConsole.collectAsStateWithLifecycle()
    val isTtydReady by VmController.ttydReadyState.collectAsStateWithLifecycle()
    val showRemoteDesktopDialog by viewModel.remoteDesktopDialogState.collectAsStateWithLifecycle()

    LaunchedEffect(isTtydReady) {
        // Refresh when console becomes ready
        if (isTtydReady) {
            Log.d("MainScreen", "Ttyd became ready. Adding tab")
            viewModel.addTab()
        }
    }

    if (showRemoteDesktopDialog) {
        RemoteDesktopDialog(
            viewModel = viewModel,
            quickViewPossible = false,
            onDismissRequest = { viewModel.toggleRemoteDesktopDialog() },
            onConfirm = { quickView, newConfig, copyPass ->
                viewModel.toggleRemoteDesktopDialog()
            },
        )
    }

    LaunchedEffect(isFreeformWindow) { viewModel.setIsFreeformWindow(isFreeformWindow) }

    val adjustedToolbarBg = rememberAdjustedToolbarBg()

    DynamicSystemCaptionBarThemeEffect(adjustedToolbarBg)

    var showOverflowMenu by remember { mutableStateOf(false) }

    BoxWithConstraints {
        val isCompact = maxWidth < 600.dp
        val captionBarInsets = WindowInsets.captionBar
        val isCaptionBarVisible = WindowInsets.isCaptionBarVisible
        val toolbarBtnSize =
            if (isCaptionBarVisible) DESKTOP_TOOLBAR_BTN_SIZE else MOBILE_TOOLBAR_BTN_SIZE
        val toolbarCornerRadius =
            if (isCaptionBarVisible) DESKTOP_TOOLBAR_BTN_CORNER_RADIUS
            else MOBILE_TOOLBAR_BTN_CORNER_RADIUS
        val layoutDirection = LocalLayoutDirection.current
        val toolbarModifier =
            if (isCaptionBarVisible) {
                // Programmatically calculate the absolute End insets required to keep toolbar
                // controls strictly out of WindowManager Freeform caption resize boundaries and
                // non-excludable mandatory system touch targets.
                val systemInsetsEnd =
                    WindowInsets.captionBar
                        .union(WindowInsets.systemGestures)
                        .union(WindowInsets.tappableElement)
                        .asPaddingValues()
                        .calculateEndPadding(layoutDirection)

                // Enforce a stable minimum safe bounds fallback to ensure consistent control
                // visibility in edge cases where window insets are uninitialized or undersized.
                val dynamicEndPadding = max(systemInsetsEnd, FALLBACK_TOOLBAR_END_PADDING)

                Modifier.fillMaxWidth()
                    .windowInsetsTopHeight(captionBarInsets)
                    .background(adjustedToolbarBg)
                    .padding(start = TOOLBAR_START_PADDING, end = dynamicEndPadding)
            } else {
                Modifier.fillMaxWidth()
                    .background(adjustedToolbarBg)
                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
                    // Completely remove bottom padding (Zero Bottom Gap) to flawlessly connect
                    // multi-tab bases and corner adjoining fillets directly to the terminal view
                    // container:
                    .padding(start = 0.dp, end = 0.dp, top = 4.dp, bottom = 0.dp)
            }

        Column {
            if (!isFullscreen) {
                Box(modifier = toolbarModifier) {
                    val captionEndPadding =
                        WindowInsets.captionBar
                            .asPaddingValues()
                            .calculateEndPadding(LocalLayoutDirection.current)
                    val safeControlsPadding = max(captionEndPadding, CONTROLS_SAFE_WIDTH)

                    Box(
                        // Strictly anchor to BottomStart so multi-tab layouts touch the actual
                        // layout floor without micro vertical margins
                        modifier =
                            Modifier.align(Alignment.BottomStart)
                                .padding(end = safeControlsPadding),
                        contentAlignment = Alignment.BottomStart,
                    ) {
                        if (true) {
                            TerminalTabBar(
                                tabs = tabs,
                                selectedTabId =
                                    if (displayState == DisplayState.Normal) null
                                    else selectedTabId,
                                onTabSelected = { tabId -> viewModel.selectTab(tabId) },
                                onTabClosed = { tabId -> viewModel.closeTab(tabId) },
                                onAddTab = { viewModel.addTab() },
                                onAddConsoleTab = { viewModel.addConsoleTab() },
                                tabBarBg = adjustedToolbarBg,
                                tabBarState = tabBarState,
                                onDragStart = { tabId -> viewModel.startDragging(tabId) },
                                onDragUpdate = { pos -> viewModel.updateDragPosition(pos) },
                                onDragStop = { viewModel.stopDragging() },
                                onDragVirtualTargetIndexUpdate = { idx ->
                                    viewModel.updateVirtualTargetIndex(idx)
                                },
                            )
                        }
                    }
                    val controlsAlignment =
                        if (isCaptionBarVisible) Alignment.CenterEnd else Alignment.BottomEnd
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        // Ensure slightly elevated bottom padding so miniature standalone
                        // multi-buttons float elegantly above the bottom terminal screen floor
                        // in desktop mode. In mobile mode, connect buttons to the base floor.
                        modifier =
                            Modifier.align(controlsAlignment)
                                .padding(end = CONTROLS_EDGE_MARGIN, bottom = 0.dp)
                                .systemGestureExclusion(),
                    ) {
                        // DisplayController(viewModel = viewModel)
                        IconButton(
                            onClick = {
                                val proto = VmController.remoteDesktop?.proto
                                if (proto != null && proto != IkoiService.RD_UNKNOWN && proto != IkoiService.RD_NONE) {
                                    viewModel.toggleRemoteDesktopDialog()
                                }
                            }
                        ) {
                            Icon(Icons.Outlined.Monitor, contentDescription = stringResource(R.string.dispctrl_hint_options))
                        }
                        Spacer(modifier = Modifier.width(TOOLBAR_BTN_SPACING))
                        // Separate standalone miniature visual background Surface specifically for
                        // Output Overflow:
                        Surface(
                            shape = RoundedCornerShape(toolbarCornerRadius),
                            color =
                                if (isCaptionBarVisible)
                                    MaterialTheme.colorScheme.secondaryContainer
                                else Color.Transparent,
                            contentColor =
                                if (isCaptionBarVisible)
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(toolbarBtnSize),
                        ) {
                            Box {
                                IconButton(
                                    onClick = { showOverflowMenu = !showOverflowMenu },
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = stringResource(R.string.more_options),
                                        modifier = Modifier.size(TOOLBAR_BTN_ICON_SIZE),
                                        tint =
                                            if (isCaptionBarVisible)
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                TerminalOverflowMenu(
                                    expanded = showOverflowMenu,
                                    onDismissRequest = { showOverflowMenu = false },
                                    onNewWindow = {
                                        showOverflowMenu = false
                                        viewModel.createNewWindow()
                                    },
                                    onSettings = {
                                        showOverflowMenu = false
                                        if (isCompact) {
                                            viewModel.setShowSettings(true)
                                        } else {
                                            viewModel.openSettings(SettingsDestination.Theming)
                                        }
                                        viewModel.setIsImeVisible(false)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (displayState == DisplayState.Normal) {
                Box(modifier = Modifier.fillMaxSize()) {
                    key(isFullscreen) { DisplayScreen(viewModel = viewModel) }
                }
            } else {
                if (selectedTabId == SettingsTabInfo.ID) {
                    SettingsScreen(onBack = { viewModel.setShowSettings(false) })
                } else {
                    selectedTabId?.let { TerminalScreen(state.terminalAddress, it, viewModel) }
                }
            }
        }
    }
}

enum class RemoteDesktopOption(val titleRes: Int, val descRes: Int) {
    QUICK_VIEW(R.string.remote_desktop_quick_view, R.string.remote_desktop_quick_view_desc),
    CONFIGURED_VIEW(R.string.remote_desktop_view_in_app, R.string.remote_desktop_view_in_app_desc);

    companion object {
        fun getDefault(quickViewPossible: Boolean): RemoteDesktopOption {
            if (quickViewPossible) return QUICK_VIEW
            else return CONFIGURED_VIEW
        }
    }
}

@Composable
fun RemoteDesktopDialog(
    viewModel: MainViewModel,
    quickViewPossible: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: (RemoteDesktopOption, Boolean, Boolean) -> Unit,
) {
    // FIXME: quick view (freerdp only), red warning, actual cross-run persist, screen size (multiples of 30 inside safe margins should be good)
    // options: quick view vs. open an RDP app. is options when aFreeRDP is installed and active, else title.
    // checkboxes: share config (only when quick view is selected), copy password
    // turning any of these from on to off shows red warning, but not if they were like that before
    var selected by remember { mutableStateOf(RemoteDesktopOption.getDefault(quickViewPossible)) }
    var newConfig by remember { mutableStateOf(true) }
    var copyPass by remember { mutableStateOf(true) }
    val context = LocalContext.current
    var launchError by remember { mutableStateOf(false) }

    LaunchedEffect(quickViewPossible) {
        if (selected == RemoteDesktopOption.QUICK_VIEW && !quickViewPossible) {
            selected = RemoteDesktopOption.CONFIGURED_VIEW
        }
    }

    if (launchError) {
        val onDismissError = {
            launchError = false
            onDismissRequest()
        }
        AlertDialog(
            onDismissRequest = onDismissError,
            title = { Text(stringResource(R.string.remote_desktop_view_launch_title)) },
            text = {
                Text(stringResource(R.string.remote_desktop_no_rdp_app))
            },
            confirmButton = {
                TextButton(onClick = onDismissError) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.remote_desktop_view_launch_title)) },
        text = {
            Column {
                Column(Modifier.selectableGroup()) {
                    RemoteDesktopOption.entries.forEachIndexed { index, option ->
                        val enabled = option != RemoteDesktopOption.QUICK_VIEW || quickViewPossible
                        val isSelected = option == selected
                        SettingsListItem(
                            headlineContent = {
                                Text(stringResource(option.titleRes))
                            },
                            supportingContent = {
                                Text(stringResource(option.descRes))
                            },
                            leadingContent = { RadioButton(selected = isSelected, enabled=enabled, onClick = null) },
                            modifier =
                                Modifier.selectable(
                                    enabled = enabled,
                                    selected = isSelected,
                                    onClick = { selected = option },
                                    role = Role.RadioButton,
                                ),
                        )
                    }
                }
                Column {
                    AnimatedVisibility(
                        visible = selected == RemoteDesktopOption.CONFIGURED_VIEW,
                        enter = slideInHorizontally(initialOffsetX = { it }),
                        exit = slideOutHorizontally(targetOffsetX = { it }),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .toggleable(value = newConfig, role = Role.Switch) { newConfig = it }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Switch(checked = newConfig, onCheckedChange = { newConfig = it })
                            Text(
                                modifier = Modifier.padding(start = 16.dp),
                                text = stringResource(R.string.remote_desktop_new_config),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .toggleable(value = copyPass, role = Role.Switch) { copyPass = it }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Switch(checked = copyPass, onCheckedChange = { copyPass = it })
                        Text(
                            modifier = Modifier.padding(start = 16.dp),
                            text = stringResource(R.string.remote_desktop_copy_password),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                viewRemoteDesktop(selected, newConfig, copyPass, context) {
                    launchError = true
                }
                if (!launchError) {
                    onConfirm(selected, newConfig, copyPass)
                }
            }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

fun viewRemoteDesktop(
    mode: RemoteDesktopOption,
    newConfig: Boolean,
    copyPass: Boolean,
    context: Context,
    onLaunchError: () -> Unit,
) {
    val remoteDesktop = VmController.remoteDesktop
    if (remoteDesktop == null) return
    VmController.enablePortForwarding(remoteDesktop.port, true)
    val doCopyPass = {
        if (copyPass) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.let { cm ->
                val clip: ClipData = ClipData.newPlainText("RDP password", remoteDesktop.pass)
                cm.setPrimaryClip(clip)
            }
        }
    }
    when (remoteDesktop.proto) {
        IkoiService.RD_RDP -> {
            when (mode) {
                RemoteDesktopOption.QUICK_VIEW -> {}
                RemoteDesktopOption.CONFIGURED_VIEW -> {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        if (newConfig) {
                            val rdpUri = makeRdpConfigFile(context, remoteDesktop.port)
                            if (rdpUri == null) return // User specified newConfig, but can't. Break visibly
                            setDataAndType(rdpUri, "application/x-rdp")
                        } else {
                            type = "application/x-rdp"
                        }
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        context.startActivity(intent)
                        Log.i("MainScreen", "Opened .rdp file viewing.")
                        doCopyPass()
                    } catch (e: Exception) {
                        Log.w("MainScreen", "Failed to launch viewing .rdp file: ", e)
                        onLaunchError()
                    }
                }
            }
        }
        else -> { return }
    }
}

fun makeRdpConfigFile(context: Context, port: Int): Uri? {
    // val rdpFile = image.installDir.resolve(KOI_CONFIG_FILENAME)
    val dir = context.getFileStreamPath(KoiService.RD_SHARE_DIR)
    val rdpFile = dir.resolve(KoiService.RD_SHARE_RDP)
    try {
        Files.createDirectories(dir.toPath())
        val stream = FileOutputStream(rdpFile)
        stream.write(
            // This is the default saved from aFreeRDP
"""
full address:s:localhost
username:s:droid
session bpp:i:32
disable wallpaper:i:0
allow font smoothing:i:1
allow desktop composition:i:1
disable menu anims:i:0
disable themes:i:0
disable full window drag:i:0
"""
            .replace("localhost", "localhost:${port}")
            .toByteArray()
        )
        stream.close()
    } catch (e: Exception) {
        Log.w("MainScreen", "Failed to create .rdp file. Skipping.", e)
        return null
    }
    
    val rdpUri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", rdpFile)
    Log.d("MainScreen", "Intent with Uri.fromFile($rdpFile) = ${Uri.fromFile(rdpFile)}")
    Log.d("MainScreen", "Intent with FileProvider.getUriForFile($rdpFile) = ${rdpUri}")
    return rdpUri
}

private suspend fun handleError(
    activity: Activity,
    snackbarHostState: SnackbarHostState,
    handler: MainUiState.ErrorHandler,
    viewModel: MainViewModel,
    settingsViewModel: SettingsViewModel,
) {
    Log.i("MainScreen", "handleError called with: $handler")
    val (messageId, actionLabel, action) =
        when (handler) {
            is MainUiState.ErrorHandler.ReportBug -> {
                val actionLabel =
                        activity.getString(R.string.error_btn_report_bug)
                Triple(
                    R.string.error_title,
                    actionLabel,
                    {
                        if (Application.betterBugEnabled) {
                            val error = handler.error
                            val exception = error as? Exception ?: Exception(error)
                            BetterBugLauncher.launchBetterBugActivity(activity, exception)
                        } else {
                            viewModel.setShowIfError(true)
                        }
                    },
                )
            }
            is MainUiState.ErrorHandler.OomError ->
                Triple(
                    R.string.error_oom_message,
                    activity.getString(R.string.error_btn_settings),
                    {
                        settingsViewModel.setShowMemoryDialog(true)
                        viewModel.openSettings(SettingsDestination.Advanced)
                    },
                )
            is MainUiState.ErrorHandler.RebootLoopError ->
                Triple(
                    R.string.error_reboot_loop_message,
                    activity.getString(R.string.error_btn_settings),
                    { viewModel.openSettings(SettingsDestination.Recovery) },
                )
        }

    val result =
        snackbarHostState.showSnackbar(
            message = activity.getString(messageId),
            actionLabel = actionLabel,
            duration = SnackbarDuration.Indefinite,
        )
    if (result == SnackbarResult.ActionPerformed) {
        action()
    }
}

@Composable
fun FontAdjustOverlay(viewModel: MainViewModel, settingsViewModel: SettingsViewModel) {
    val fontSize by settingsViewModel.fontSize.collectAsStateWithLifecycle()
    // Back up the initial font size when the overlay is first displayed.
    val initialFontSize = remember { fontSize }
    var textValue by remember(fontSize) { mutableStateOf(fontSize.toString()) }
    val currentParsedSize = textValue.toIntOrNull()
    val isError =
        currentParsedSize == null ||
            currentParsedSize !in SettingsViewModel.MIN_FONT_SIZE..SettingsViewModel.MAX_FONT_SIZE

    AlertDialog(
        onDismissRequest = {
            settingsViewModel.setFontSize(initialFontSize)
            viewModel.stopFontAdjustMode()
            viewModel.setShowSettings(false)
        },
        title = { Text(stringResource(R.string.settings_font_size_title)) },
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            ) {
                // Decrease [-] button
                IconButton(
                    onClick = {
                        currentParsedSize?.let {
                            if (it > SettingsViewModel.MIN_FONT_SIZE) {
                                val newSize = it - 1
                                textValue = newSize.toString()
                                settingsViewModel.setFontSize(newSize)
                            }
                        }
                    },
                    enabled =
                        currentParsedSize != null &&
                            currentParsedSize > SettingsViewModel.MIN_FONT_SIZE,
                ) {
                    Icon(imageVector = Icons.Default.Remove, contentDescription = "Decrease")
                }

                // Manual size text field
                OutlinedTextField(
                    value = textValue,
                    onValueChange = { newValue ->
                        if (newValue.isEmpty() || newValue.all { it.isDigit() }) {
                            textValue = newValue
                            newValue.toIntOrNull()?.let {
                                if (
                                    it in
                                        SettingsViewModel.MIN_FONT_SIZE..SettingsViewModel
                                                .MAX_FONT_SIZE
                                ) {
                                    settingsViewModel.setFontSize(it)
                                }
                            }
                        }
                    },
                    isError = isError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(80.dp).padding(horizontal = 8.dp),
                    textStyle =
                        MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.Center),
                    singleLine = true,
                )

                // Increase [+] button
                IconButton(
                    onClick = {
                        currentParsedSize?.let {
                            if (it < SettingsViewModel.MAX_FONT_SIZE) {
                                val newSize = it + 1
                                textValue = newSize.toString()
                                settingsViewModel.setFontSize(newSize)
                            }
                        }
                    },
                    enabled =
                        currentParsedSize != null &&
                            currentParsedSize < SettingsViewModel.MAX_FONT_SIZE,
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = "Increase")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    currentParsedSize?.let {
                        if (
                            it in SettingsViewModel.MIN_FONT_SIZE..SettingsViewModel.MAX_FONT_SIZE
                        ) {
                            settingsViewModel.setFontSize(it)
                        }
                    }
                    viewModel.stopFontAdjustMode()
                    viewModel.setShowSettings(false)
                },
                enabled = !isError,
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    settingsViewModel.setFontSize(initialFontSize)
                    viewModel.stopFontAdjustMode()
                    viewModel.setShowSettings(false)
                }
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
fun GlobalForwardingDialog(viewModel: MainViewModel) {
    AlertDialog(
        onDismissRequest = { viewModel.setGlobalForwardingDialog(false) },
        title = { Text(stringResource(R.string.dialog_global_forwarding_title)) },
        text = { Text(stringResource(R.string.dialog_global_forwarding_message)) },
        confirmButton = {
            TextButton(onClick = { viewModel.enableGlobalAutoForwarding() }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.setGlobalForwardingDialog(false) }) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
fun UrlForwardingOnboardingDialog(viewModel: MainViewModel) {
    var selectedOption by rememberSaveable { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.onboarding_url_forwarding_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.onboarding_url_forwarding_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(16.dp))
                LinkHandlingOptions(
                    autoForwardUrls = selectedOption,
                    onAutoForwardUrlsChange = { selectedOption = it },
                    showDivider = false,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { viewModel.setUrlForwardingPreference(selectedOption) }) {
                Text(stringResource(R.string.onboarding_url_forwarding_btn_save))
            }
        },
    )
}

@Composable
private fun OverflowMenuItem(@StringRes textResId: Int, icon: ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                stringResource(textResId),
                style =
                    MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface
                    ),
            )
        },
        leadingIcon = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        },
        onClick = onClick,
    )
}

@Composable
private fun TerminalOverflowMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onNewWindow: () -> Unit,
    onSettings: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier =
            Modifier.width(MENU_OVERFLOW_WIDTH)
                .clip(RoundedCornerShape(MENU_OVERFLOW_CORNER_RADIUS))
                .systemGestureExclusion(),
        properties = PopupProperties(clippingEnabled = false, focusable = true),
        shape = RoundedCornerShape(MENU_OVERFLOW_CORNER_RADIUS),
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = MENU_OVERFLOW_ELEVATION,
    ) {
        OverflowMenuItem(
            textResId = R.string.menu_new_window,
            icon = Icons.Default.OpenInNew,
            onClick = onNewWindow,
        )
        OverflowMenuItem(
            textResId = R.string.settings_title,
            icon = Icons.Default.Settings,
            onClick = onSettings,
        )
    }
}

@Composable
private fun ExitVmConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    suppressDialog: Boolean,
    onSuppressDialogChange: (Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_dlg_title_exit_vm)) },
        text = {
            Column {
                Text(stringResource(R.string.terminal_dlg_message_exit_vm))
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSuppressDialogChange(!suppressDialog) }
                            .padding(vertical = 8.dp),
                ) {
                    Checkbox(
                        checked = suppressDialog,
                        onCheckedChange = onSuppressDialogChange,
                        colors =
                            CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.error),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.terminal_dlg_chkbox_dont_ask_again),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
            ) {
                Text(stringResource(R.string.terminal_dlg_btn_stop_vm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

private fun Color.blend(overlay: Color, amount: Float): Color {
    return Color(
        red = this.red + (overlay.red - this.red) * amount,
        green = this.green + (overlay.green - this.green) * amount,
        blue = this.blue + (overlay.blue - this.blue) * amount,
        alpha = this.alpha,
    )
}

@Composable
private fun rememberAdjustedToolbarBg(): Color {
    val themeViewModel: ThemeViewModel = viewModel()
    val currentTheme by themeViewModel.currentTheme.collectAsStateWithLifecycle()
    val themeColors = rememberAnimatedTerminalThemeColors(currentTheme = currentTheme)
    val activeTabBg = themeColors.background
    val windowInfo = LocalWindowInfo.current
    val isWindowFocused = windowInfo.isWindowFocused

    val systemSurface = MaterialTheme.colorScheme.surface
    return remember(activeTabBg, systemSurface, isWindowFocused) {
        val activeLuminance = activeTabBg.luminance()
        val surfaceLuminance = systemSurface.luminance()
        val lighter = kotlin.math.max(activeLuminance, surfaceLuminance)
        val darker = kotlin.math.min(activeLuminance, surfaceLuminance)
        val contrastRatio = (lighter + 0.05f) / (darker + 0.05f)

        // The contrast ratio threshold between the active tab background and the system surface.
        // If the contrast ratio is lower than this threshold, we apply artificial color
        // blending to secure distinct contrast.
        val contrastThreshold = 1.22f

        // The blending ratio based on the window focus state.
        // When the window is focused (active), a higher blend ratio (0.16f) is applied to ensure
        // clear contrast.
        // When unfocused, a subtler blend ratio (0.064f) is applied to reduce visual distraction.
        // Adjusted by reducing both focus (0.2f -> 0.16f) and unfocus (0.08f -> 0.064f) ratios by
        // 20%.
        val blendAmount = if (isWindowFocused) 0.16f else 0.064f

        if (contrastRatio < contrastThreshold) {
            if (activeLuminance > 0.5f) {
                systemSurface.blend(Color.Black, blendAmount)
            } else {
                systemSurface.blend(Color.White, blendAmount)
            }
        } else {
            if (!isWindowFocused) {
                // Even if the contrast is already sufficient, we apply an additional 4% blending
                // (reduced by 20% from the original 5%) to subtly represent the deactivated state
                // when the window loses focus.
                systemSurface.blend(
                    if (surfaceLuminance > 0.5f) Color.Black else Color.White,
                    0.04f,
                )
            } else {
                systemSurface
            }
        }
    }
}

@Composable
private fun DynamicSystemCaptionBarThemeEffect(
    adjustedToolbarBg: Color,
    view: View = LocalView.current,
    context: Context = LocalContext.current,
) {
    val windowInfo = LocalWindowInfo.current
    val isWindowFocused = windowInfo.isWindowFocused
    LaunchedEffect(adjustedToolbarBg, view, isWindowFocused) {
        if (!view.isInEditMode) {
            val activity = context as? Activity
            activity?.let { act ->
                val taskDesc =
                    ActivityManager.TaskDescription.Builder()
                        .setBackgroundColor(adjustedToolbarBg.toArgb())
                        .build()
                act.setTaskDescription(taskDesc)
            }
            val window = activity?.window
            window?.let {
                it.setBackgroundDrawable(ColorDrawable(adjustedToolbarBg.toArgb()))
                val isLight = adjustedToolbarBg.luminance() > 0.5f
                WindowCompat.getInsetsController(it, view).isAppearanceLightStatusBars = isLight
                it.insetsController?.setCaptionBarAppearance(isLight = isLight)
            }
        }
    }
}

@Composable
fun ErrorScreen(error: Throwable, onDismiss: () -> Unit, onReset: () -> Unit) {
    val error = error as? Exception ?: Exception(error)
    Column(
        modifier =
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.error_title),
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Left,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(32.dp))
        Box(modifier = Modifier.fillMaxWidth().weight(4f)) {
            Text(
                text = Log.getStackTraceString(error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.matchParentSize().verticalScroll(rememberScrollState()),
            )
        }
        Spacer(modifier = Modifier.height(32.dp))
        val colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        )
        Row(modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Spacer(modifier = Modifier.width(32.dp))
            Button(
                onClick = {
                    onDismiss()
                    onReset()
                },
                modifier = Modifier.weight(1f).fillMaxHeight(),
                colors = colors,
            ) {
                val textResId = R.string.settings_graphics_dlg_btn_restart
                Text(text = stringResource(textResId), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.width(32.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                colors = colors,
            ) {
                val textResId = R.string.settings_graphics_dlg_btn_later
                Text(text = stringResource(textResId), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.width(32.dp))
        }
        Spacer(modifier = Modifier.weight(1f))
    }
}
