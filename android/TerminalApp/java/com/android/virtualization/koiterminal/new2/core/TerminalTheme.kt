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

import org.json.JSONObject

/**
 * Represents a color theme for the terminal.
 *
 * It holds the color values for background, foreground, and the 16 ANSI colors. It also supports
 * conversion to a JavaScript object for xterm.js compatibility.
 */
data class TerminalTheme(
    val name: String,
    val background: String? = null,
    val foreground: String? = null,
    val black: String? = null,
    val red: String? = null,
    val green: String? = null,
    val yellow: String? = null,
    val blue: String? = null,
    val magenta: String? = null,
    val cyan: String? = null,
    val white: String? = null,
    val brightBlack: String? = null,
    val brightRed: String? = null,
    val brightGreen: String? = null,
    val brightYellow: String? = null,
    val brightBlue: String? = null,
    val brightMagenta: String? = null,
    val brightCyan: String? = null,
    val brightWhite: String? = null,
    val selectionBackground: String? = null,
    val selectionForeground: String? = null,
    val cursor: String? = null,
    val cursorAccent: String? = null,
    val isPreset: Boolean = false,
    val isInvalid: Boolean = false,
) {
    /** Converts the theme to a JSON string suitable for xterm.js options. */
    fun toJson(): String {
        return toJsObject().toString()
    }

    /** Converts the theme to a JSONObject for xterm.js options. */
    fun toJsObject(): JSONObject {
        val theme = JSONObject()
        background?.let { theme.put("background", it) }
        foreground?.let { theme.put("foreground", it) }
        black?.let { theme.put("black", it) }
        red?.let { theme.put("red", it) }
        green?.let { theme.put("green", it) }
        yellow?.let { theme.put("yellow", it) }
        blue?.let { theme.put("blue", it) }
        magenta?.let { theme.put("magenta", it) }
        cyan?.let { theme.put("cyan", it) }
        white?.let { theme.put("white", it) }
        brightBlack?.let { theme.put("brightBlack", it) }
        brightRed?.let { theme.put("brightRed", it) }
        brightGreen?.let { theme.put("brightGreen", it) }
        brightYellow?.let { theme.put("brightYellow", it) }
        brightBlue?.let { theme.put("brightBlue", it) }
        brightMagenta?.let { theme.put("brightMagenta", it) }
        brightCyan?.let { theme.put("brightCyan", it) }
        brightWhite?.let { theme.put("brightWhite", it) }
        selectionBackground?.let { theme.put("selectionBackground", it) }
        selectionForeground?.let { theme.put("selectionForeground", it) }
        cursor?.let { theme.put("cursor", it) }
        cursorAccent?.let { theme.put("cursorAccent", it) }
        return theme
    }

    fun isLight(): Boolean {
        if (isInvalid) return false
        // If name contains "dark", it's dark even if it also contains "light".
        if (name.contains("dark", ignoreCase = true)) return false
        if (name.contains("light", ignoreCase = true)) return true

        val bg = background ?: "#000000"
        if (!bg.startsWith("#") || (bg.length != 7 && bg.length != 4)) return false

        val r: Int
        val g: Int
        val b: Int
        if (bg.length == 7) {
            r = bg.substring(1, 3).toInt(16)
            g = bg.substring(3, 5).toInt(16)
            b = bg.substring(5, 7).toInt(16)
        } else {
            r = bg.substring(1, 2).repeat(2).toInt(16)
            g = bg.substring(2, 3).repeat(2).toInt(16)
            b = bg.substring(3, 4).repeat(2).toInt(16)
        }

        // Standard formula for relative luminance
        val luminance = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
        return luminance > 0.5
    }
}
