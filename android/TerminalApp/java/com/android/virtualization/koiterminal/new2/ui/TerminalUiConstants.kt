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

import androidx.annotation.VisibleForTesting
import androidx.compose.ui.unit.dp

/**
 * Highly cohesive system-wide UI dimension constraints and structural parameters shared across
 * standard Compose display screens.
 */

// --- 1. Window & Freeform Toolbar Bounds ---

/** Minimum guaranteed end padding for the desktop Freeform toolbar when insets are undersized. */
internal val FALLBACK_TOOLBAR_END_PADDING = 200.dp

/** Start padding applied to the toolbar to clear left-side window management actions. */
internal val TOOLBAR_START_PADDING = 96.dp

/**
 * Minimum fallback spatial allowance reserved for trailing functional control multi-buttons when
 * insets are uninitialized or highly undersized.
 */
internal val CONTROLS_SAFE_WIDTH = 120.dp

/**
 * Physical safe distance margin applied to the trailing edge of functional controls containers
 * (Display Settings, Overflow Menu). Prevents severe touch awkwardness on edge curved displays and
 * ensures robust non-clipped Material touch target metrics when adjacent to system back-gesture
 * boundary zones.
 */
internal val CONTROLS_EDGE_MARGIN = 12.dp

// --- 2. Multi-Tab Sizing & Inter-Tab Fillet Constraints ---

/** Overall bounding total vertical height for the horizontal horizontal multi-tab layout track. */
internal val TAB_BAR_HEIGHT = 50.dp

/** The maximum non-compressed display width constraint for each terminal tab. */
@VisibleForTesting internal val MAX_TAB_WIDTH = 150.dp

/** The minimal compressed display width constraint enforced before avoiding scrolls. */
@VisibleForTesting internal val MIN_TAB_WIDTH = 52.dp

/**
 * Width threshold governing non-selected tab closing action visibility. When dynamic tab allocation
 * compresses total dimensional width below this allowance, the trailing close icon button is
 * completely suppressed on non-active companion tabs to preserve highly legible title text
 * rendering real-estate.
 */
internal val COMPRESSED_TAB_WIDTH_THRESHOLD = 100.dp

/**
 * Height constraints for multi-tabs. In desktop mode, a shorter tab height is used to maintain an
 * open top space, allowing users to easily drag and move the window. In mobile mode, standard touch
 * target dimensions are used.
 */
internal val DESKTOP_TAB_HEIGHT_NORMAL = 40.dp
internal val DESKTOP_TAB_HEIGHT = 34.dp
internal val DESKTOP_TAB_EXTRA_HEIGHT = 6.dp
internal val MOBILE_TAB_HEIGHT = 48.dp

/** Standard boundary and corner rounding radius explicitly bounding inter-tab adjoining fillets. */
internal val TAB_FILLET_RADIUS = 12.dp

/** Vertical non-intrusive height constraint bounding inter-tab visual separators. */
internal val TAB_SEPARATOR_HEIGHT = 14.dp

/** Horizontal width bounding the scrollable track's left and right DstIn edge fading masks. */
internal val TAB_SCROLL_FADE_WIDTH = 32.dp

// --- 3. Standalone Toolbar Button Constraints ---

/** Bounding structural dimensions (width and height) for standalone toolbar buttons. */
internal val DESKTOP_TOOLBAR_BTN_SIZE = DESKTOP_TAB_HEIGHT
internal val MOBILE_TOOLBAR_BTN_SIZE = MOBILE_TAB_HEIGHT

/** Corner rounding radius allocating highly circular boundaries for standalone toolbar controls. */
internal val DESKTOP_TOOLBAR_BTN_CORNER_RADIUS = 17.dp
internal val MOBILE_TOOLBAR_BTN_CORNER_RADIUS = 24.dp

/** Internal graphical icon rendering constraints within toolbar control wrappers. */
internal val TOOLBAR_BTN_ICON_SIZE = 20.dp

/** Horizontal spacing separation distance explicitly disjoining companion toolbar buttons. */
internal val TOOLBAR_BTN_SPACING = 6.dp

/** The absolute hit bounding box width for the persistent trailing Add Tab (+) action. */
@VisibleForTesting internal val DESKTOP_BTN_ADD_WIDTH = DESKTOP_TOOLBAR_BTN_SIZE
@VisibleForTesting internal val MOBILE_BTN_ADD_WIDTH = MOBILE_TOOLBAR_BTN_SIZE

// --- 4. Output Overflow Menu Popup Card ---

/** Width constraint explicit to the interactive in-app settings overflow popup menu card. */
internal val MENU_OVERFLOW_WIDTH = 200.dp

/** Corner rounding boundary defining the rounded rectangular structure of the overflow card. */
internal val MENU_OVERFLOW_CORNER_RADIUS = 16.dp

/** Tonal elevation applied to lift the floating popup container over standard screen content. */
internal val MENU_OVERFLOW_ELEVATION = 8.dp
