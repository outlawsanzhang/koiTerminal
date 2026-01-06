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

import android.content.res.Configuration
import android.view.WindowInsets as ViewWindowInsets
import android.view.WindowInsetsAnimation
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * A container that manages IME visibility and animations for terminal screens. It ensures that the
 * stable padding information is only updated after the IME animation ends to prevent flickering. It
 * also displays the ModifierKeys synced with the IME animation.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImeAwareContainer(
    modifier: Modifier = Modifier,
    isFocused: Boolean = true,
    isFullscreen: Boolean = false,
    hasPhysicalKeyboard: Boolean = false,
    isImeRequested: Boolean = false,
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    toggledKeys: Set<ExtraKey> = emptySet(),
    onKeyAction: (ExtraKey, Int) -> Unit,
    content: @Composable (stablePadding: Dp) -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    // Stable padding that only updates after animations end
    var currentBottomPadding by remember {
        mutableStateOf(view.rootWindowInsets.getBottomPadding(density, isFullscreen))
    }
    // Use rootWindowInsets directly to bypass consumption by Scaffold/other components.
    var isWindowImeVisible by remember {
        mutableStateOf(view.rootWindowInsets?.isVisible(ViewWindowInsets.Type.ime()) ?: false)
    }

    // This hidden View acts as a listener for WindowInsets animations and state changes.
    AndroidView(
        factory = { ctx ->
            android.view.View(ctx).apply {
                visibility = android.view.View.GONE
                setOnApplyWindowInsetsListener { _, insets ->
                    isWindowImeVisible = insets.isVisible(ViewWindowInsets.Type.ime())
                    insets
                }
                setWindowInsetsAnimationCallback(
                    object : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
                        override fun onProgress(
                            insets: ViewWindowInsets,
                            runningAnimations: MutableList<WindowInsetsAnimation>,
                        ): ViewWindowInsets = insets

                        override fun onEnd(animation: WindowInsetsAnimation) {
                            if (animation.typeMask and ViewWindowInsets.Type.ime() != 0) {
                                currentBottomPadding =
                                    rootWindowInsets.getBottomPadding(density, isFullscreen)
                                isWindowImeVisible =
                                    rootWindowInsets.isVisible(ViewWindowInsets.Type.ime())
                            }
                        }
                    }
                )
            }
        }
    )

    val modifierKeysHeight = if (isLandscape) 40.dp else 80.dp

    // We should show Modifier Keys if the IME is logically visible AND (it has height OR user
    // requested it OR no physical keyboard is connected).
    // This formula ensures Modifier Keys follow the visual state of the Soft IME 100%,
    // while correctly handling Desktop mode's zero-height IME and filtering out system-level
    // "visibility" lies when HW KB is connected.
    val shouldShowModifierKeys =
        isWindowImeVisible &&
            (currentBottomPadding > 0.dp || isImeRequested || !hasPhysicalKeyboard)

    // Notify the caller about IME visibility changes only if we are focused.
    LaunchedEffect(isWindowImeVisible, currentBottomPadding, hasPhysicalKeyboard, isFocused) {
        if (isFocused) {
            val isVisuallyVisible =
                if (isWindowImeVisible) {
                    // System says visible. We confirm it visually if:
                    // 1. It occupies space (Phone mode)
                    // 2. OR no physical keyboard is connected (Desktop mode soft-IME)
                    currentBottomPadding > 0.dp || !hasPhysicalKeyboard
                } else {
                    false
                }

            // We ONLY sync back if it's definitely hidden OR it's definitely visible.
            // We do NOT sync 'true' if it's a potential system lie (visible=true, height=0,
            // hasKB=true).
            // This allows the user to manually override via isImeRequested while keeping automatic
            // cleanup robust.
            if (!isVisuallyVisible) {
                delay(500)
                onImeVisibilityChanged(false)
            } else if (currentBottomPadding > 0.dp || !hasPhysicalKeyboard) {
                onImeVisibilityChanged(true)
            }
        }
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        // Provide the stable total bottom height (IME + ModifierKeys) to the content
        val stableTotalPadding =
            currentBottomPadding + (if (shouldShowModifierKeys) modifierKeysHeight else 0.dp)

        content(stableTotalPadding)

        // Modifier Keys Layer: Follows IME animation in real-time.
        if (shouldShowModifierKeys) {
            val imeInsets =
                if (isFullscreen) {
                    WindowInsets.ime
                } else {
                    WindowInsets.ime.exclude(WindowInsets.navigationBars)
                }
            Box(modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(imeInsets)) {
                ModifierKeys(toggledKeys = toggledKeys, onKeyAction = onKeyAction)
            }
        }
    }
}

/** Calculates the bottom padding required for the IME, optionally including navigation bars. */
private fun ViewWindowInsets?.getBottomPadding(density: Density, isFullscreen: Boolean): Dp {
    val bottom =
        if (this != null) {
            val imeInsets = getInsets(ViewWindowInsets.Type.ime())
            if (isFullscreen) {
                // In fullscreen, include navigation bars height because MainScreen doesn't provide
                // it
                imeInsets.bottom
            } else {
                val navInsets = getInsets(ViewWindowInsets.Type.navigationBars())
                (imeInsets.bottom - navInsets.bottom).coerceAtLeast(0)
            }
        } else {
            0
        }
    return with(density) { bottom.toDp() }
}
