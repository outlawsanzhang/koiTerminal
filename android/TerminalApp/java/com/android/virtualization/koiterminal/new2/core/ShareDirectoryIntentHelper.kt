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

object ShareDirectoryIntentHelper {
    const val ACTION_SHARE_DIRECTORY = "com.android.virtualization.terminal.action.SHARE_DIRECTORY"
    const val SCHEME_CONTENT = "content"

    /**
     * Validates whether the given [action] and [scheme] correspond to a valid share directory
     * intent. Only [ACTION_SHARE_DIRECTORY] with `content://` scheme is allowed.
     */
    fun isValidShareDirectoryIntent(action: String?, scheme: String?): Boolean {
        return action == ACTION_SHARE_DIRECTORY && scheme == SCHEME_CONTENT
    }

    /**
     * Sanitizes raw display path string by replacing newlines and carriage returns with spaces to
     * prevent UI spoofing in confirmation dialogs.
     */
    fun sanitizeDisplayPath(rawPath: String): String {
        return rawPath.replace("\n", " ").replace("\r", " ")
    }
}
