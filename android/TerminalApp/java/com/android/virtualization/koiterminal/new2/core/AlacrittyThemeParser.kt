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

import android.util.Log
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale

/**
 * A simple parser for Alacritty color themes in TOML format.
 *
 * It maps Alacritty's color sections (primary, normal, bright, etc.) to the TerminalTheme
 * properties used by xterm.js.
 */
object AlacrittyThemeParser {
    private const val TAG = "AlacrittyThemeParser"

    /**
     * Parses an Alacritty TOML theme from an InputStream.
     *
     * @param inputStream The stream containing the TOML data.
     * @param defaultName The name to use if the TOML does not specify one.
     * @return A TerminalTheme object if parsing is successful and contains required colors, null
     *   otherwise.
     */
    fun parse(inputStream: InputStream, defaultName: String): TerminalTheme? {
        val colors = mutableMapOf<String, String>()
        var currentSection = ""
        var themeName = defaultName

        try {
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                reader.forEachLine { line ->
                    val trimmedLine = line.trim()
                    if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) return@forEachLine

                    if (trimmedLine.startsWith("[") && trimmedLine.endsWith("]")) {
                        currentSection = trimmedLine.substring(1, trimmedLine.length - 1)
                        return@forEachLine
                    }

                    val parts = trimmedLine.split("=", limit = 2)
                    if (parts.size == 2) {
                        val key = parts[0].trim()
                        val value = parts[1].trim().trim('"').trim('\'')

                        when (currentSection) {
                            "colors.primary" -> colors[key] = value
                            "colors.normal" -> colors[key] = value
                            "colors.bright" -> {
                                // Alacritty defines bright colors as 'black', 'red', etc. under the
                                // [colors.bright] section. However, xterm.js expects them in
                                // CamelCase format like 'brightBlack', 'brightRed'.
                                val capitalizedKey = key.replaceFirstChar {
                                    it.titlecase(Locale.ROOT)
                                }
                                colors["bright$capitalizedKey"] = value
                            }
                            "colors.selection" -> {
                                if (key == "background") colors["selectionBackground"] = value
                                if (key == "text") colors["selectionForeground"] = value
                            }
                            "colors.cursor" -> {
                                if (key == "cursor" || key == "background") colors["cursor"] = value
                                if (key == "text") colors["cursorAccent"] = value
                            }
                            "" -> if (key == "name") themeName = value
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading theme stream", e)
            return null
        }

        // A valid theme must at least have background and foreground colors.
        if (colors["background"] == null || colors["foreground"] == null) {
            Log.w(TAG, "Theme is missing required background or foreground colors")
            return null
        }

        return TerminalTheme(
            name = themeName,
            background = colors["background"],
            foreground = colors["foreground"],
            black = colors["black"],
            red = colors["red"],
            green = colors["green"],
            yellow = colors["yellow"],
            blue = colors["blue"],
            magenta = colors["magenta"],
            cyan = colors["cyan"],
            white = colors["white"],
            brightBlack = colors["brightBlack"],
            brightRed = colors["brightRed"],
            brightGreen = colors["brightGreen"],
            brightYellow = colors["brightYellow"],
            brightBlue = colors["brightBlue"],
            brightMagenta = colors["brightMagenta"],
            brightCyan = colors["brightCyan"],
            brightWhite = colors["brightWhite"],
            selectionBackground = colors["selectionBackground"],
            selectionForeground = colors["selectionForeground"],
            cursor = colors["cursor"],
            cursorAccent = colors["cursorAccent"],
        )
    }
}
