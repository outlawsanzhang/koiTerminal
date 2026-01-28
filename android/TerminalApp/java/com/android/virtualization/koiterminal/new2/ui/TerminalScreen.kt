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

import android.graphics.Color as AndroidGraphicsColor
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isCaptionBarVisible
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.TerminalView
import com.android.virtualization.koiterminal.new2.core.ConsoleView
import com.android.virtualization.koiterminal.new2.core.ShortcutHandler
import com.android.virtualization.koiterminal.new2.core.TerminalAddress
import com.android.virtualization.koiterminal.new2.core.TerminalSession
import com.android.virtualization.koiterminal.new2.core.TerminalSessionType
import com.android.virtualization.koiterminal.new2.core.TerminalTheme
import com.android.virtualization.koiterminal.new2.core.TtyView
import com.android.virtualization.koiterminal.new2.core.TtydView
import com.android.virtualization.koiterminal.new2.core.TtyCView
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.ui.main.MainViewModel
import com.android.virtualization.koiterminal.new2.ui.main.SettingsTabInfo
import com.android.virtualization.koiterminal.new2.ui.main.TabBarState
import com.android.virtualization.koiterminal.new2.ui.main.TabInfo
import com.android.virtualization.koiterminal.new2.ui.main.TerminalTabInfo
import com.android.virtualization.koiterminal.new2.ui.main.TerminalUiState
import com.android.virtualization.koiterminal.new2.ui.main.TerminalViewModel
import com.android.virtualization.koiterminal.new2.ui.main.ThemeViewModel
import kotlinx.coroutines.yield

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TerminalTabBar(
    tabs: List<TabInfo>,
    selectedTabId: String?,
    onTabSelected: (String) -> Unit,
    onTabClosed: (String) -> Unit,
    onAddTab: () -> Unit,
    onAddConsoleTab: () -> Unit,
    tabBarBg: Color,
    tabBarState: TabBarState,
    onDragStart: (String) -> Unit,
    onDragUpdate: (Offset) -> Unit,
    onDragStop: () -> Unit,
    onDragVirtualTargetIndexUpdate: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentTabs = tabs
    val dragInfo = tabBarState.dragInfo
    val movingTabId = dragInfo.movingTabId
    val dragPosition = dragInfo.dragPosition
    val virtualTargetIndex = dragInfo.virtualTargetIndex
    val draggedTabOriginalIndex = dragInfo.draggedTabOriginalIndex

    val themeViewModel: ThemeViewModel = viewModel()
    val currentTheme by themeViewModel.currentTheme.collectAsStateWithLifecycle()

    val themeColors = rememberAnimatedTerminalThemeColors(currentTheme = currentTheme)
    val activeTabBg = themeColors.background
    val activeTabFg = themeColors.foreground

    val selectedTab = tabs.find { it.id == selectedTabId }
    val isSettingsSelected = selectedTab is SettingsTabInfo

    val settingsTabBg = MaterialTheme.colorScheme.background
    val settingsTabFg = MaterialTheme.colorScheme.onBackground

    val currentActiveBg = if (isSettingsSelected) settingsTabBg else activeTabBg
    val currentActiveFg = if (isSettingsSelected) settingsTabFg else activeTabFg

    val isDesktopWindowingMode = WindowInsets.isCaptionBarVisible
    val tabHeight = if (isDesktopWindowingMode) DESKTOP_TAB_HEIGHT_NORMAL else MOBILE_TAB_HEIGHT

    // Component B: Container wrapping Component A (tabs) and the Add Tab (+) button.
    // External modifier (weight(1f, fill=false)) is combined here.
    BoxWithConstraints(modifier = modifier) {
        val maxAvailableWidth = maxWidth

        val scrollState = rememberScrollState()
        var previousTabsSize by remember { mutableStateOf(tabs.size) }

        Row(
            verticalAlignment = Alignment.Bottom,
            modifier =
                Modifier.wrapContentWidth(Alignment.Start)
                    .height(TAB_BAR_HEIGHT)
                    .background(tabBarBg),
        ) {
            if (tabs.isEmpty()) {
                return@Row
            }

            key(tabs.size) {
                val selectedTabIndex = tabs.indexOfFirst { it.id == selectedTabId }
                val dropDownButtonWidth = 0.dp
                val btnAddWidth =
                    if (isDesktopWindowingMode) DESKTOP_BTN_ADD_WIDTH else MOBILE_BTN_ADD_WIDTH

                // TODO(b/522513316): Support compressing tabs further down to 52.dp and display
                // a hover tooltip with exact full titles and live terminal previews when hover
                // is active.
                val tabWidth =
                    calculateDynamicTabWidth(
                        tabsCount = tabs.size,
                        maxAvailableWidth = maxAvailableWidth,
                        addButtonWidth = btnAddWidth,
                        dropDownButtonWidth = dropDownButtonWidth,
                        filletRadius = TAB_FILLET_RADIUS,
                        maxTabWidth = MAX_TAB_WIDTH,
                        minTabWidth = MIN_TAB_WIDTH,
                    )

                val exactTabsWidth = tabWidth * tabs.size
                val totalFilletBoxesWidth = TAB_FILLET_RADIUS * (tabs.size + 1)
                val totalNeededTabsAreaWidth = exactTabsWidth + totalFilletBoxesWidth

                val isScrollNeeded =
                    totalNeededTabsAreaWidth >
                        (maxAvailableWidth - btnAddWidth - dropDownButtonWidth)

                val viewportWidth = maxAvailableWidth - btnAddWidth - dropDownButtonWidth
                val localDensity = LocalDensity.current
                var tabBarBounds by remember { mutableStateOf(Rect.Zero) }
                var tabBoundsMap by remember { mutableStateOf(mapOf<String, TabLayoutData>()) }
                var pointerWindowPos by remember { mutableStateOf(Offset.Zero) }

                LaunchedEffect(selectedTabId, tabs.size) {
                    if (!isScrollNeeded || tabs.size <= 1) return@LaunchedEffect
                    yield() // Allow layout engine to complete measuring multi-tab widths

                    if (tabs.size > previousTabsSize) {
                        scrollState.animateScrollTo(scrollState.maxValue)
                        previousTabsSize = tabs.size
                        return@LaunchedEffect
                    }
                    previousTabsSize = tabs.size

                    val index = tabs.indexOfFirst { it.id == selectedTabId }
                    if (index < 0) return@LaunchedEffect
                    when (index) {
                        0 -> scrollState.animateScrollTo(0)
                        tabs.lastIndex -> scrollState.animateScrollTo(scrollState.maxValue)
                        else -> {
                            val fadePx = with(localDensity) { TAB_SCROLL_FADE_WIDTH.roundToPx() }
                            val needVisibleStartX = (tabWidth * index) + (TAB_FILLET_RADIUS * index)
                            val needVisibleEndX =
                                needVisibleStartX + TAB_FILLET_RADIUS + tabWidth + TAB_FILLET_RADIUS

                            val startPx = with(localDensity) { needVisibleStartX.roundToPx() }
                            val endPx = with(localDensity) { needVisibleEndX.roundToPx() }
                            val viewportPx = with(localDensity) { viewportWidth.roundToPx() }

                            val currentScroll = scrollState.value
                            if (startPx < currentScroll + fadePx) {
                                scrollState.animateScrollTo((startPx - fadePx).coerceAtLeast(0))
                            } else if (endPx > currentScroll + viewportPx - fadePx) {
                                scrollState.animateScrollTo(
                                    (endPx - viewportPx + fadePx).coerceAtMost(scrollState.maxValue)
                                )
                            }
                        }
                    }
                }

                val tabRowModifier =
                    if (!isScrollNeeded) {
                        Modifier.width(totalNeededTabsAreaWidth)
                    } else {
                        Modifier.weight(1f, fill = false)
                    }

                val showLeftFade by remember {
                    derivedStateOf { isScrollNeeded && tabs.size > 1 && scrollState.value > 0 }
                }
                val showRightFade by remember {
                    derivedStateOf {
                        isScrollNeeded &&
                            tabs.size > 1 &&
                            scrollState.maxValue > 0 &&
                            scrollState.value < scrollState.maxValue
                    }
                }

                // The Pure Native Scroll Wrapper: Apply multi-stop DstIn fading gradients directly
                // onto this
                // container. Since both the active multi-tabs AND the Trailing Right Fillet live
                // inside this
                // horizontal scrolling Row, they move in perfect 1:1 structural unison and dissolve
                // simultaneously!
                Box(modifier = tabRowModifier) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier =
                            Modifier.fillMaxWidth()
                                .onGloballyPositioned { coordinates ->
                                    tabBarBounds = coordinates.boundsInWindow()
                                }
                                .graphicsLayer { alpha = 0.99f }
                                .drawWithContent {
                                    drawContent()

                                    val fadeWidth = TAB_SCROLL_FADE_WIDTH.toPx()
                                    val totalWidth = size.width

                                    if (totalWidth > fadeWidth * 2) {
                                        // Left fading edge (Instant smooth mask)
                                        if (showLeftFade) {
                                            drawRect(
                                                brush =
                                                    Brush.horizontalGradient(
                                                        0.0f to Color.Transparent,
                                                        1.0f to Color.Black,
                                                        startX = 0f,
                                                        endX = fadeWidth,
                                                    ),
                                                blendMode = BlendMode.DstIn,
                                            )
                                        }

                                        // Right fading edge (Instant smooth mask)
                                        if (showRightFade) {
                                            drawRect(
                                                brush =
                                                    Brush.horizontalGradient(
                                                        0.0f to Color.Black,
                                                        1.0f to Color.Transparent,
                                                        startX = totalWidth - fadeWidth,
                                                        endX = totalWidth,
                                                    ),
                                                blendMode = BlendMode.DstIn,
                                            )
                                        }
                                    }
                                }
                                .then(
                                    if (isScrollNeeded && tabs.size > 1)
                                        Modifier.horizontalScroll(scrollState)
                                    else Modifier
                                )
                                .pointerInput(Unit) {
                                    // Long press is required so it does not interfere with the
                                    // horizontal scroll
                                    // of the tab bar scroll container.
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { localOffset ->
                                            // Translate local touch position to absolute
                                            // window-relative coordinates
                                            // so that we can accurately check overlaps with other
                                            // tabs.
                                            val windowOffset = tabBarBounds.topLeft + localOffset
                                            pointerWindowPos = windowOffset
                                            val hitEntry =
                                                tabBoundsMap.entries.find {
                                                    it.value.bounds.contains(windowOffset)
                                                }
                                            if (hitEntry != null) {
                                                onDragStart(hitEntry.key)
                                                onDragUpdate(windowOffset)
                                            }
                                        },
                                        onDrag = { change, dragAmount ->
                                            change.consume()
                                            val windowOffset =
                                                tabBarBounds.topLeft + change.position
                                            pointerWindowPos = windowOffset
                                            onDragUpdate(windowOffset)

                                            val targetIndex =
                                                calculateTargetIndex(
                                                    windowOffset.x,
                                                    tabBarBounds.left,
                                                    tabWidth,
                                                    localDensity,
                                                    currentTabs.size,
                                                )
                                            onDragVirtualTargetIndexUpdate(targetIndex)
                                        },
                                        onDragEnd = { onDragStop() },
                                        onDragCancel = { onDragStop() },
                                    )
                                },
                    ) {
                        tabs.forEachIndexed { index, tab ->
                            val tabViewModel: TerminalViewModel? =
                                if (tab is TerminalTabInfo) viewModel(key = tab.id) else null
                            val isSelected = tab.id == selectedTabId

                            val offsetDp =
                                remember(virtualTargetIndex, draggedTabOriginalIndex, index) {
                                    derivedStateOf {
                                        val calculated =
                                            if (
                                                virtualTargetIndex == -1 ||
                                                    draggedTabOriginalIndex == -1 ||
                                                    tab.id == movingTabId
                                            ) {
                                                0.dp
                                            } else {
                                                val shiftWidth = tabWidth + TAB_FILLET_RADIUS
                                                // Shift adjacent tabs to make room for the dragged
                                                // tab at the virtual target index.
                                                when {
                                                    // Dragging from left to right: shift
                                                    // intermediate tabs to the left
                                                    draggedTabOriginalIndex <
                                                        virtualTargetIndex -> {
                                                        if (
                                                            index in
                                                                (draggedTabOriginalIndex +
                                                                    1)..virtualTargetIndex
                                                        ) {
                                                            -shiftWidth
                                                        } else {
                                                            0.dp
                                                        }
                                                    }
                                                    // Dragging from right to left: shift
                                                    // intermediate tabs to the right
                                                    draggedTabOriginalIndex >
                                                        virtualTargetIndex -> {
                                                        if (
                                                            index in
                                                                virtualTargetIndex until
                                                                    draggedTabOriginalIndex
                                                        ) {
                                                            shiftWidth
                                                        } else {
                                                            0.dp
                                                        }
                                                    }
                                                    else -> 0.dp
                                                }
                                            }
                                        calculated
                                    }
                                }
                            val animSpec =
                                remember(virtualTargetIndex) {
                                    if (virtualTargetIndex == -1) {
                                        snap<Dp>()
                                    } else {
                                        spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMedium,
                                        )
                                    }
                                }
                            val animatedOffset by
                                animateDpAsState(
                                    targetValue = offsetDp.value,
                                    animationSpec = animSpec,
                                    label = "tabOffsetAnimation",
                                )
                            val finalOffset = if (movingTabId == null) 0.dp else animatedOffset

                            Row(
                                verticalAlignment = Alignment.Bottom,
                                modifier = Modifier.offset(x = finalOffset),
                            ) {

                                // Guarantee a permanent leading anchor box for the very first tab
                                // so that if Tab 0 is active, its left fillet cleanly touches the
                                // far left
                                // edge.
                                if (index == 0) {
                                    Box(
                                        modifier =
                                            Modifier.width(TAB_FILLET_RADIUS).height(tabHeight),
                                        contentAlignment = Alignment.BottomStart,
                                    ) {
                                        if (isSelected && tab.id != movingTabId) {
                                            ActiveTabLeftFillet(
                                                activeBg = currentActiveBg,
                                                tabBarBg = tabBarBg,
                                                height = tabHeight,
                                            )
                                        }
                                    }
                                }

                                // 2) Main Tab Composable (tabWidth)
                                TerminalTab(
                                    tab = tab,
                                    selected = isSelected,
                                    isMoving = false,
                                    tabWidth = tabWidth,
                                    tabHeight = tabHeight,
                                    isMultiTab = tabs.size > 1,
                                    isLastTab = tabs.size == 1,
                                    activeBg = currentActiveBg,
                                    activeFg = currentActiveFg,
                                    tabBarBg = tabBarBg,
                                    onTabSelected = { onTabSelected(tab.id) },
                                    onTabClosed = { onTabClosed(tab.id) },
                                    tabViewModel = tabViewModel,
                                    onGloballyPositioned = { bounds, title ->
                                        tabBoundsMap =
                                            tabBoundsMap + (tab.id to TabLayoutData(bounds, title))
                                    },
                                    modifier =
                                        Modifier.graphicsLayer {
                                            alpha = if (tab.id == movingTabId) 0f else 1f
                                        },
                                )

                                // 3) Inter-Tab Box (12.dp)
                                if (index < tabs.lastIndex) {
                                    val isCurrentActive = isSelected && tab.id != movingTabId
                                    val isNextActive =
                                        tabs[index + 1].id == selectedTabId &&
                                            tabs[index + 1].id != movingTabId

                                    Box(
                                        modifier =
                                            Modifier.width(TAB_FILLET_RADIUS).height(tabHeight),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        when {
                                            isCurrentActive ->
                                                ActiveTabRightFillet(
                                                    activeBg = currentActiveBg,
                                                    tabBarBg = tabBarBg,
                                                    height = tabHeight,
                                                )
                                            isNextActive ->
                                                ActiveTabLeftFillet(
                                                    activeBg = currentActiveBg,
                                                    tabBarBg = tabBarBg,
                                                    height = tabHeight,
                                                )
                                            else -> {
                                                Box(
                                                    modifier =
                                                        Modifier.height(TAB_SEPARATOR_HEIGHT)
                                                            .width(1.dp)
                                                            .background(
                                                                MaterialTheme.colorScheme
                                                                    .outlineVariant
                                                            )
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 4) Trailing Right Anchor Box (TAB_FILLET_RADIUS): Native part of the
                        // scrolling Row!
                        // If the absolute last tab is currently active, render its trailing Right
                        // Fillet here.
                        // Otherwise, remain a pure spacing boundary so scrolling tabs do not touch
                        // the
                        // Add button.
                        Box(
                            modifier = Modifier.width(TAB_FILLET_RADIUS).height(tabHeight),
                            contentAlignment = Alignment.BottomStart,
                        ) {
                            if (
                                selectedTabIndex != -1 &&
                                    selectedTabIndex == tabs.lastIndex &&
                                    tabs.isNotEmpty() &&
                                    tabs.last().id != movingTabId
                            ) {
                                ActiveTabRightFillet(
                                    activeBg = currentActiveBg,
                                    tabBarBg = tabBarBg,
                                    height = tabHeight,
                                )
                            }
                        }
                    }

                    if (movingTabId != null) {
                        val movingTab = currentTabs.find { it.id == movingTabId }
                        if (movingTab != null) {
                            val tabViewModel: TerminalViewModel? =
                                if (movingTab is TerminalTabInfo) viewModel(key = movingTab.id)
                                else null

                            Box(
                                contentAlignment = Alignment.BottomStart,
                                modifier =
                                    Modifier.align(Alignment.BottomStart)
                                        .offset {
                                            val relativeX = dragPosition.x - tabBarBounds.left
                                            val halfTabWidthPx = (tabWidth / 2).toPx()
                                            // Ensure maxOffset is non-negative.
                                            val maxOffset =
                                                (tabBarBounds.width - tabWidth.toPx())
                                                    .coerceAtLeast(0f)
                                            val offsetStyleX =
                                                (relativeX - halfTabWidthPx).coerceIn(0f, maxOffset)
                                            IntOffset(offsetStyleX.toInt(), 0)
                                        }
                                        .offset(
                                            y =
                                                if (isDesktopWindowingMode)
                                                    -DESKTOP_TAB_EXTRA_HEIGHT
                                                else 0.dp
                                        )
                                        .width(tabWidth)
                                        .height(
                                            if (isDesktopWindowingMode) DESKTOP_TAB_HEIGHT
                                            else MOBILE_TAB_HEIGHT
                                        ),
                            ) {
                                TerminalTab(
                                    tab = movingTab,
                                    selected = true,
                                    isMoving = true,
                                    tabWidth = tabWidth,
                                    tabHeight =
                                        if (isDesktopWindowingMode) DESKTOP_TAB_HEIGHT
                                        else MOBILE_TAB_HEIGHT,
                                    isMultiTab = currentTabs.size > 1,
                                    isLastTab = false,
                                    activeBg = currentActiveBg,
                                    activeFg = currentActiveFg,
                                    tabBarBg = tabBarBg,
                                    onTabSelected = {},
                                    onTabClosed = {},
                                    tabViewModel = tabViewModel,
                                    onGloballyPositioned = { _, _ -> },
                                )
                            }
                        }
                    }
                }

                val addButtonShape =
                    if (
                        selectedTabIndex != -1 &&
                            selectedTabIndex == tabs.lastIndex &&
                            tabs.isNotEmpty() &&
                            tabs.last().id != movingTabId
                    ) {
                        RoundedCornerShape(
                            topStart = 8.dp,
                            topEnd = 8.dp,
                            bottomStart = 12.dp,
                            bottomEnd = 0.dp,
                        )
                    } else {
                        RoundedCornerShape(8.dp)
                    }

                val addButtonModifier = Modifier.offset(
                        y = if (isDesktopWindowingMode) -DESKTOP_TAB_EXTRA_HEIGHT else 0.dp
                    )
                    .size(
                        if (isDesktopWindowingMode) DESKTOP_TOOLBAR_BTN_SIZE
                        else MOBILE_TOOLBAR_BTN_SIZE
                    )
                    .background(tabBarBg, addButtonShape)
                    .clip(addButtonShape)
                    .systemGestureExclusion()

                IconButton(
                    onClick = onAddTab,
                    modifier = addButtonModifier,
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = stringResource(R.string.terminal_hint_btn_add_tab),
                        modifier = Modifier.size(TOOLBAR_BTN_ICON_SIZE),
                    )
                }

                IconButton(
                    onClick = onAddConsoleTab,
                    modifier = addButtonModifier,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add_console_connection),
                        contentDescription = stringResource(R.string.terminal_hint_btn_add_tab),
                        modifier = Modifier.size(TOOLBAR_BTN_ICON_SIZE),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TerminalTab(
    tab: TabInfo,
    selected: Boolean,
    isMoving: Boolean,
    tabWidth: Dp,
    tabHeight: Dp,
    isMultiTab: Boolean,
    isLastTab: Boolean,
    activeBg: Color,
    activeFg: Color,
    tabBarBg: Color,
    onTabSelected: () -> Unit,
    onTabClosed: () -> Unit,
    tabViewModel: TerminalViewModel?,
    onGloballyPositioned: (Rect, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var tabBounds by remember { mutableStateOf(Rect.Zero) }
    // TODO(b/522513318): Implement an embedded live terminal view rendering preview thumbnail
    // when tabs are highly highly compressed.
    var showCloseDialog by remember { mutableStateOf(false) }
    var hasTextOverflow by remember { mutableStateOf(false) }

    val title =
        when (tab) {
            is SettingsTabInfo -> stringResource(R.string.settings_title)
            is TerminalTabInfo -> {
                val titleFlow = remember(tabViewModel) { tabViewModel?.title }
                val titleState = titleFlow?.collectAsStateWithLifecycle(initialValue = "")
                titleState?.value ?: ""
            }
        }

    val isDesktopWindowingMode = WindowInsets.isCaptionBarVisible
    val interactionSource = remember { MutableInteractionSource() }
    val isHighlyCompressed = tabWidth <= COMPRESSED_TAB_WIDTH_THRESHOLD
    val showCloseButton = if (isHighlyCompressed) selected else true

    val closeButtonSize = if (isDesktopWindowingMode) 20.dp else 28.dp
    val textStyle =
        if (isDesktopWindowingMode) MaterialTheme.typography.bodyMedium
        else MaterialTheme.typography.titleSmall

    val isHovered by interactionSource.collectIsHoveredAsState()

    if (showCloseDialog) {
        AlertDialog(
            onDismissRequest = { showCloseDialog = false },
            title = { Text(stringResource(R.string.terminal_dlg_title_close_tab)) },
            text = { Text(stringResource(R.string.terminal_dlg_message_close_tab)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        tabViewModel?.terminalClose()
                        onTabClosed()
                        showCloseDialog = false
                    }
                ) {
                    Text(stringResource(R.string.terminal_dlg_btn_close))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloseDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    // Non-selected tabs or the tab currently being dragged are visually slightly smaller
    // (reduced height and added bottom padding) to create a visual depth/elevation layer.
    val isReducedSize = !selected
    val rowAlignment = if (isDesktopWindowingMode) Alignment.Top else Alignment.CenterVertically
    val rowTopPadding = if (isDesktopWindowingMode) 7.dp else 2.dp

    val tabShape =
        when {
            isMoving -> RoundedCornerShape(12.dp)
            selected ->
                RoundedCornerShape(
                    topStart = 12.dp,
                    topEnd = 12.dp,
                    bottomStart = 0.dp,
                    bottomEnd = 0.dp,
                )
            else -> RoundedCornerShape(8.dp)
        }

    Tab(
        selected = selected,
        onClick = onTabSelected,
        interactionSource = interactionSource,
        modifier =
            modifier
                .systemGestureExclusion()
                .width(tabWidth)
                .height(tabHeight)
                .padding(top = 0.dp, bottom = if (isReducedSize) 4.dp else 0.dp)
                .onGloballyPositioned { coordinates ->
                    tabBounds = coordinates.boundsInWindow()
                    onGloballyPositioned(tabBounds, title)
                }
                .background(if (selected) activeBg else tabBarBg, shape = tabShape)
                .clip(tabShape),
    ) {
        if (isHovered) {
            Popup(alignment = Alignment.BottomStart, offset = IntOffset(0, 4)) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    shadowElevation = 8.dp,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
        Row(
            verticalAlignment = rowAlignment,
            modifier =
                Modifier.fillMaxSize()
                    .padding(start = 8.dp, end = 8.dp, top = rowTopPadding, bottom = 2.dp),
        ) {
            Text(
                text = title,
                color = if (selected) activeFg else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                style = textStyle,
                onTextLayout = { hasTextOverflow = it.hasVisualOverflow },
                modifier =
                    Modifier.weight(1f)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .offset(y = if (isDesktopWindowingMode) (-2).dp else 0.dp)
                        .graphicsLayer { alpha = 0.99f }
                        .drawWithContent {
                            drawContent()
                            if (hasTextOverflow && isMultiTab) {
                                drawRect(
                                    brush =
                                        Brush.horizontalGradient(
                                            0.8f to Color.Black,
                                            1f to Color.Transparent,
                                        ),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                        },
            )
            // Show close button dynamically based on selection, hover interaction, or desktop
            // window mode.
            // A persistent Spacer prevents horizontal text title micro-jitters transitions.
            if (showCloseButton) {
                IconButton(
                    onClick = {
                        when (tab) {
                            is SettingsTabInfo -> onTabClosed()
                            is TerminalTabInfo -> {
                                if (isLastTab) {
                                    onTabClosed()
                                } else if (isDesktopWindowingMode) {
                                    tabViewModel?.terminalClose()
                                    onTabClosed()
                                } else {
                                    showCloseDialog = true
                                }
                            }
                        }
                    },
                    modifier = Modifier.size(closeButtonSize).padding(start = 2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.terminal_hint_btn_close_tab),
                        tint =
                            if (selected) activeFg.copy(alpha = 0.8f)
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(terminalAddress: TerminalAddress?, tabId: String, mainViewModel: MainViewModel) {
    val themeViewModel: ThemeViewModel = viewModel()
    val currentTheme by themeViewModel.currentTheme.collectAsStateWithLifecycle()

    val themeColors = rememberAnimatedTerminalThemeColors(currentTheme = currentTheme)
    val activeBg = themeColors.background
    val activeFg = themeColors.foreground

    val terminalViewModel: TerminalViewModel = viewModel(key = tabId)
    val terminalUiState by terminalViewModel.uiState.collectAsStateWithLifecycle()
    val useVirtioConsole by VmController.useVirtioConsole.collectAsStateWithLifecycle()
    val localContext = LocalContext.current
    val terminalView: TtyView? =
        remember(terminalAddress, tabId, useVirtioConsole, localContext) {
            val view = terminalViewModel.getOrCreateView(tabId, terminalAddress)
            if (view !is ConsoleView) {
                /**
                 * Separation of Concerns: TtydView detects physical shortcut combinations
                 * synchronously but lacks Activity access (due to detached WindowContext
                 * embedding). This root UI screen layer bridges the raw key event to
                 * ShortcutHandler.dispatch using the fully capable LocalContext ComponentActivity.
                 */
                view?.onShortcutDetected = { event ->
                    (localContext as? ComponentActivity)?.let { activity ->
                        ShortcutHandler.dispatch(activity, event)
                    }
                }
            }
            view
        }
    val isConsole = terminalView !is TtydView
    Log.d("TerminalScreen", "Composing TerminalScreen with isConsole=$isConsole tabs=${mainViewModel.tabs.collectAsStateWithLifecycle()} terminalUiState=$terminalUiState terminalView=$terminalView")
    if (terminalView == null) return

    val storedImeVisibility by mainViewModel.isImeVisible.collectAsStateWithLifecycle()
    val hasPhysicalKeyboard by mainViewModel.hasPhysicalKeyboard.collectAsStateWithLifecycle()
    LaunchedEffect(hasPhysicalKeyboard) {
        TerminalViewModel.sendKeyboardStateToConsoleView(hasPhysicalKeyboard)
    }

    val pendingCommandToExecute by
        terminalViewModel.pendingCommandToExecute.collectAsStateWithLifecycle()

    LaunchedEffect(pendingCommandToExecute, terminalView) {
        val pending = pendingCommandToExecute
        if (pending != null && terminalView is TtydView) {
            Log.d(
                "TerminalScreen",
                "Executing custom scheme command for tab $tabId: ${pending.command}, goBackground=${pending.goBackground}",
            )
            terminalView.onCommandInjected = { success ->
                if (pending.goBackground && success) {
                    mainViewModel.moveToBackground()
                }
            }
            terminalView.executeCommand(pending.command)
            terminalViewModel.clearPendingCommand()
        }
    }

    val isWindowImeVisible = WindowInsets.isImeVisible
    // isFocused is used to track whether this tab is currently active and focused.
    // This is necessary to gate IME visibility synchronization; only the focused tab
    // should update the global IME state to avoid infinite loops and race conditions
    // during tab switching.
    var isFocused by remember { mutableStateOf(false) }

    var toggledKeys by remember { mutableStateOf(setOf<ExtraKey>()) }
    val resetToggledKeys = {
        if (toggledKeys.isNotEmpty()) {
            toggledKeys = emptySet()
            terminalView.disableCtrlKey()
            terminalView.disableShiftKey()
            terminalView.disableAltKey()
        }
    }

    // 1. Sync ViewModel state to UI (Show/Hide Keyboard)
    LaunchedEffect(tabId, storedImeVisibility, terminalUiState) {
        if (terminalUiState is TerminalUiState.Ready) {
            mainViewModel.clearRebootLoopCounter()
            val view = terminalView.asView()
            view.post {
                if (!view.hasFocus()) {
                    view.requestFocus()
                }
                if (storedImeVisibility) {
                    terminalView.showSoftInput()
                } else {
                    terminalView.hideSoftInput()
                }
            }
        }
    }

    ImeAwareContainer(
        isFocused = isFocused,
        hasPhysicalKeyboard = hasPhysicalKeyboard,
        isImeRequested = storedImeVisibility,
        onImeVisibilityChanged = { visible ->
            if (storedImeVisibility != visible) {
                mainViewModel.setIsImeVisible(visible)
            }
        },
        toggledKeys = toggledKeys,
        onKeyAction = { key, action ->
            if (TOGGLEABLE_KEYS.contains(key)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    if (toggledKeys.contains(key)) {
                        toggledKeys = toggledKeys - key
                        if (key == ExtraKey.CTRL) {
                            terminalView.disableCtrlKey()
                        } else if (key == ExtraKey.SHIFT) {
                            terminalView.disableShiftKey()
                        } else if (key == ExtraKey.ALT) {
                            terminalView.disableAltKey()
                        }
                    } else {
                        toggledKeys = toggledKeys + key
                        if (key == ExtraKey.CTRL) {
                            terminalView.mapCtrlKey()
                            terminalView.enableCtrlKey()
                        } else if (key == ExtraKey.SHIFT) {
                            terminalView.enableShiftKey()
                        } else if (key == ExtraKey.ALT) {
                            terminalView.enableAltKey()
                        }
                    }
                }
            } else {
                // Many terminal emulators send esc for alt for historical reason. We should
                // do the same.
                if (toggledKeys.contains(ExtraKey.ALT)) {
                    (terminalView as? TerminalView)?.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE))
                }

                val metaState =
                    if (toggledKeys.contains(ExtraKey.SHIFT)) {
                        KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                    } else {
                        0
                    }

                key.keyCode?.let { keyCode ->
                    if (metaState != 0) {
                        val time = SystemClock.uptimeMillis()
                        terminalView.asView().dispatchKeyEvent(
                            KeyEvent(
                                time,
                                time,
                                action,
                                keyCode,
                                0,
                                metaState,
                                0,
                                0,
                                0,
                                android.view.InputDevice.SOURCE_KEYBOARD,
                            )
                        )
                    } else {
                        terminalView.asView().dispatchKeyEvent(KeyEvent(action, keyCode))
                    }
                }
                if (action == KeyEvent.ACTION_UP) {
                    resetToggledKeys()
                }
            }
        },
    ) { stablePadding ->
        Box(
            modifier = Modifier.fillMaxSize().background(activeBg).padding(bottom = stablePadding),
            contentAlignment = Alignment.Center,
        ) {
            when (terminalUiState) {
                is TerminalUiState.Ready -> {
                    key(tabId) {
                        DisposableEffect(terminalView) {
                            terminalView.onResume()
                            terminalView.onKeyProcessed = { resetToggledKeys() }
                            onDispose {
                                terminalView.onPause()
                                terminalView.onKeyProcessed = null
                            }
                        }
                        AndroidView(
                            factory = {
                                terminalView.asView().apply {
                                    setOnFocusChangeListener { _, hasFocus ->
                                        isFocused = hasFocus
                                        if (hasFocus) {
                                            terminalView.showSoftInput()
                                        } else {
                                            resetToggledKeys()
                                        }
                                    }
                                    post {
                                        if (!hasFocus()) {
                                            requestFocus()
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
                is TerminalUiState.Connecting -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = activeFg)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.terminal_message_connecting),
                            color = activeFg,
                        )
                    }
                }
                is TerminalUiState.Disconnected -> {
                    Text(
                        text = stringResource(R.string.terminal_message_disconnected),
                        color = activeFg,
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = activeFg)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(R.string.terminal_message_initializing),
                            color = activeFg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveTabLeftFillet(activeBg: Color, tabBarBg: Color, height: Dp) {
    Box(
        modifier = Modifier.width(TAB_FILLET_RADIUS).height(height),
        contentAlignment = Alignment.BottomStart,
    ) {
        Box(
            modifier =
                Modifier.size(TAB_FILLET_RADIUS)
                    .background(activeBg)
                    .background(tabBarBg, RoundedCornerShape(bottomEnd = TAB_FILLET_RADIUS))
        )
    }
}

@Composable
private fun ActiveTabRightFillet(activeBg: Color, tabBarBg: Color, height: Dp) {
    Box(
        modifier = Modifier.width(TAB_FILLET_RADIUS).height(height),
        contentAlignment = Alignment.BottomEnd,
    ) {
        Box(
            modifier =
                Modifier.size(TAB_FILLET_RADIUS)
                    .background(activeBg)
                    .background(tabBarBg, RoundedCornerShape(bottomStart = TAB_FILLET_RADIUS))
        )
    }
}

/**
 * Calculates the exact compressed display width for individual interactive terminal tabs.
 *
 * Mathematical Layout Derivation:
 * 1. Subtract persistent companion action buttons (Add Tab, All-Tabs Dropdown) from the overall
 *    available screen constraint.
 * 2. Accommodate adjoining inter-tab fillets (`TAB_FILLET_RADIUS` boundary). For `N` instantiated
 *    tabs, the layout unconditionally reserves exactly `N + 1` bounding fillet boxes:
 *     - 1 Leading Anchor Fillet Box on the absolute left edge.
 *     - (N - 1) Inter-Tab Adjoining Fillet Boxes.
 *     - 1 Trailing Anchor Fillet Box preceding the Add Tab button.
 * 3. The remaining pure space (`availablePureTabsWidth`) is evenly partitioned across the `N`
 *    active tabs.
 * 4. The final partitioned dimension is strictly bounded within the authorized layout parameters
 *    (`minTabWidth` to `maxTabWidth`).
 */
@VisibleForTesting
internal fun calculateDynamicTabWidth(
    tabsCount: Int,
    maxAvailableWidth: Dp,
    addButtonWidth: Dp,
    dropDownButtonWidth: Dp,
    filletRadius: Dp,
    maxTabWidth: Dp,
    minTabWidth: Dp,
): Dp {
    if (tabsCount == 0) return maxTabWidth
    val availableTabsAreaWidth = maxAvailableWidth - addButtonWidth - dropDownButtonWidth
    val totalFilletBoxesWidth = filletRadius * (tabsCount + 1)
    val availablePureTabsWidth = availableTabsAreaWidth - totalFilletBoxesWidth
    val targetTabWidth = availablePureTabsWidth / tabsCount
    return targetTabWidth.coerceIn(minTabWidth, maxTabWidth)
}

/**
 * Cohesive data container mapping fully resolved Composable Terminal foreground and background
 * colors.
 */
internal data class TerminalThemeColors(val background: Color, val foreground: Color)

/**
 * Resolves, parses, and seamlessly animates unified active Terminal theme color attributes.
 * Combines safe hex string graphics parsing, standard dark mode defaults (`Color.Black`,
 * `Color.White`), and crossfade color animations into a single unified truth generator.
 */
@Composable
internal fun rememberAnimatedTerminalThemeColors(
    currentTheme: TerminalTheme?
): TerminalThemeColors {
    val isDarkTheme = isSystemInDarkTheme()
    val defaultBg = if (isDarkTheme) Color.Black else Color.White
    val defaultFg = if (isDarkTheme) Color.White else Color.Black

    val targetBg =
        remember(currentTheme, isDarkTheme) {
            currentTheme?.background?.let {
                runCatching { Color(AndroidGraphicsColor.parseColor(it)) }.getOrNull()
            } ?: defaultBg
        }

    val targetFg =
        remember(currentTheme, isDarkTheme) {
            currentTheme?.foreground?.let {
                runCatching { Color(AndroidGraphicsColor.parseColor(it)) }.getOrNull()
            } ?: defaultFg
        }

    val animatedBg by animateColorAsState(targetValue = targetBg, label = "terminalBgAnimation")
    val animatedFg by animateColorAsState(targetValue = targetFg, label = "terminalFgAnimation")

    return remember(animatedBg, animatedFg) {
        TerminalThemeColors(background = animatedBg, foreground = animatedFg)
    }
}

// Determines which slot the dragged tab is hovering over. It computes the target slot
// index using the tab width and fillet spacing as steps.
private fun calculateTargetIndex(
    pointerWindowX: Float,
    tabBarLeft: Float,
    tabWidth: Dp,
    density: androidx.compose.ui.unit.Density,
    maxIndex: Int,
): Int {
    val relX = pointerWindowX - tabBarLeft
    val tabWidthPx = with(density) { tabWidth.toPx() }
    val filletPx = with(density) { TAB_FILLET_RADIUS.toPx() }
    val stepPx = tabWidthPx + filletPx
    return (relX / stepPx).toInt().coerceIn(0, maxIndex - 1)
}

internal data class TabLayoutData(val bounds: Rect, val title: String)
