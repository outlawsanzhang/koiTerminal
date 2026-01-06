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

import com.android.virtualization.terminal.StringUtils
import java.util.regex.Pattern

object CommandValidator {
    // Block non-ASCII characters
    private val NON_ASCII_PATTERN = Pattern.compile("\\P{ASCII}")

    // Block heredoc documentation (<<)
    private val HEREDOC_PATTERN = Pattern.compile("<<")

    // Forkbomb pattern: match classic :(){ :|:& };: and variations
    private val FORKBOMB_PATTERN =
        Pattern.compile(":\\s*\\(\\s*\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:")

    // Base64 obfuscation pattern: match base64 decoding piped to shell
    // e.g. echo "..." | base64 -d | sh
    private val BASE64_OBFUSCATION_PATTERN =
        Pattern.compile(
            "(?:base64|b64decode)\\b.*\\|\\s*(?:sh|bash|zsh|eval)\\b",
            Pattern.CASE_INSENSITIVE,
        )

    // Function definition pattern: match bash-style function definitions
    // e.g. function foo { ... } or foo() { ... }
    private val FUNCTION_DEFINITION_PATTERN =
        Pattern.compile("(?:\\bfunction\\s+\\w+|\\w+\\s*\\(\\s*\\)\\s*\\{)")

    // Commands that end with & or contain something like &; or & && indicate a task being
    // backgrounded. Also block usage of bg builtin.
    private val BACKGROUND_PROCESS_PATTERN =
        Pattern.compile(
            "(?<![><&|])&(?![&>])\\s*(?:;|&&|\\|\\||$)|(?:^|;|&&|\\|\\||\\||&)\\s*\\bbg\\b"
        )

    fun isSafe(command: String): Boolean {
        if (NON_ASCII_PATTERN.matcher(command).find()) {
            return false
        }
        if (StringUtils.containsControlChars(command)) {
            return false
        }
        if (HEREDOC_PATTERN.matcher(command).find()) {
            return false
        }
        if (FORKBOMB_PATTERN.matcher(command).find()) {
            return false
        }
        if (BASE64_OBFUSCATION_PATTERN.matcher(command).find()) {
            return false
        }
        if (FUNCTION_DEFINITION_PATTERN.matcher(command).find()) {
            return false
        }
        if (BACKGROUND_PROCESS_PATTERN.matcher(command).find()) {
            return false
        }

        // TODO(b/369796030): Reconsider blocking curl/wget piped to sh/bash in the future.
        // e.g., "curl ... | sh"

        return true
    }
}
