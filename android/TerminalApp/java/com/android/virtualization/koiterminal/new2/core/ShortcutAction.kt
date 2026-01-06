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
import androidx.annotation.StringRes
import com.android.virtualization.koiterminal.R

data class KeyCombination(
    val keyCode: Int,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
) {
    override fun toString(): String {
        val parts = mutableListOf<String>()
        if (ctrl) parts.add("Ctrl")
        if (shift) parts.add("Shift")
        if (alt) parts.add("Alt")
        val keyName = KeyEvent.keyCodeToString(keyCode)
        if (keyName != null) {
            parts.add(keyName.removePrefix("KEYCODE_"))
        } else {
            parts.add("Unknown($keyCode)")
        }
        return parts.joinToString(" + ")
    }

    companion object {
        fun fromKeyEvent(event: KeyEvent): KeyCombination {
            return KeyCombination(
                keyCode = event.keyCode,
                ctrl = (event.metaState and KeyEvent.META_CTRL_MASK) != 0,
                shift = (event.metaState and KeyEvent.META_SHIFT_MASK) != 0,
                alt = (event.metaState and KeyEvent.META_ALT_MASK) != 0,
            )
        }

        fun fromJavascriptKey(
            keyCode: Int,
            key: String,
            ctrl: Boolean,
            shift: Boolean,
            alt: Boolean,
        ): KeyCombination {
            val androidKeyCode =
                when (key) {
                    "+",
                    "=" -> KeyEvent.KEYCODE_EQUALS
                    "-" -> KeyEvent.KEYCODE_MINUS
                    "0" -> KeyEvent.KEYCODE_0
                    "Tab" -> KeyEvent.KEYCODE_TAB
                    else -> {
                        if (key.length == 1 && key[0].isLetter()) {
                            KeyEvent.KEYCODE_A + (key[0].uppercaseChar() - 'A')
                        } else {
                            keyCode
                        }
                    }
                }
            return KeyCombination(androidKeyCode, ctrl, shift, alt)
        }
    }
}

enum class ShortcutMode {
    DISABLED,
    DEFAULT,
    CUSTOM,
}

enum class ShortcutScope {
    GLOBAL,
    TERMINAL,
}

enum class ShortcutAction(
    @StringRes val resId: Int,
    val scope: ShortcutScope,
    val defaultKey: KeyCombination?,
) {
    NEW_WINDOW(
        R.string.shortcut_action_new_window,
        ShortcutScope.GLOBAL,
        KeyCombination(KeyEvent.KEYCODE_N, ctrl = true, shift = true),
    ),
    NEW_TAB(
        R.string.shortcut_action_new_tab,
        ShortcutScope.GLOBAL,
        KeyCombination(KeyEvent.KEYCODE_T, ctrl = true, shift = true),
    ),
    CLOSE_TAB(
        R.string.shortcut_action_close_tab,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_W, ctrl = true, shift = true),
    ),
    NEXT_TAB(
        R.string.shortcut_action_next_tab,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_TAB, ctrl = true),
    ),
    PREV_TAB(
        R.string.shortcut_action_prev_tab,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_TAB, ctrl = true, shift = true),
    ),
    OPEN_SETTINGS(
        R.string.shortcut_action_open_settings,
        ShortcutScope.GLOBAL,
        KeyCombination(KeyEvent.KEYCODE_I, ctrl = true, shift = true),
    ),
    TOGGLE_DISPLAY(
        R.string.shortcut_action_toggle_display,
        ShortcutScope.GLOBAL,
        KeyCombination(KeyEvent.KEYCODE_D, ctrl = true, shift = true),
    ),
    FONT_ZOOM_IN(
        R.string.shortcut_action_font_zoom_in,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_EQUALS, ctrl = true),
    ),
    FONT_ZOOM_OUT(
        R.string.shortcut_action_font_zoom_out,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_MINUS, ctrl = true),
    ),
    FONT_ZOOM_RESET(
        R.string.shortcut_action_font_zoom_reset,
        ShortcutScope.TERMINAL,
        KeyCombination(KeyEvent.KEYCODE_0, ctrl = true),
    ),
}

data class ShortcutEntry(
    val action: ShortcutAction,
    val mode: ShortcutMode = ShortcutMode.DEFAULT,
    val customKey: KeyCombination? = null,
) {
    val activeKey: KeyCombination?
        get() =
            when (mode) {
                ShortcutMode.DISABLED -> null
                ShortcutMode.DEFAULT -> action.defaultKey
                ShortcutMode.CUSTOM -> customKey ?: action.defaultKey
            }
}
