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

package com.android.virtualization.koiterminal.tests

import com.android.virtualization.koiterminal.new2.core.ShareDirectoryIntentHelper
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class ShareDirectoryIntentHelperTest {

    @Test
    fun testValidShareDirectoryIntent() {
        assertThat(
                ShareDirectoryIntentHelper.isValidShareDirectoryIntent(
                    ShareDirectoryIntentHelper.ACTION_SHARE_DIRECTORY,
                    "content",
                )
            )
            .isTrue()
    }

    @Test
    fun testInvalidScheme_rejected() {
        val action = ShareDirectoryIntentHelper.ACTION_SHARE_DIRECTORY

        // file:// scheme must be rejected to prevent arbitrary local file/directory exposure
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, "file")).isFalse()

        // http/https schemes must be rejected
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, "http")).isFalse()
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, "https"))
            .isFalse()

        // custom/deep-link schemes must be rejected
        assertThat(
                ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, "android-terminal")
            )
            .isFalse()

        // Null and empty schemes
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, null)).isFalse()
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(action, "")).isFalse()
    }

    @Test
    fun testInvalidAction_rejected() {
        val scheme = "content"

        // ACTION_VIEW should not be accepted as a share directory intent
        assertThat(
                ShareDirectoryIntentHelper.isValidShareDirectoryIntent(
                    "android.intent.action.VIEW",
                    scheme,
                )
            )
            .isFalse()

        // Other actions
        assertThat(
                ShareDirectoryIntentHelper.isValidShareDirectoryIntent(
                    "android.intent.action.MAIN",
                    scheme,
                )
            )
            .isFalse()
        assertThat(
                ShareDirectoryIntentHelper.isValidShareDirectoryIntent(
                    "com.android.virtualization.terminal.action.UNKNOWN",
                    scheme,
                )
            )
            .isFalse()

        // Null and empty actions
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent(null, scheme)).isFalse()
        assertThat(ShareDirectoryIntentHelper.isValidShareDirectoryIntent("", scheme)).isFalse()
    }

    @Test
    fun testSanitizeDisplayPath_normalPath() {
        val path = "/storage/emulated/0/Documents"
        assertThat(ShareDirectoryIntentHelper.sanitizeDisplayPath(path)).isEqualTo(path)
    }

    @Test
    fun testSanitizeDisplayPath_removesNewlinesAndCarriageReturns() {
        // Newlines and carriage returns must be replaced with spaces to avoid UI spoofing in dialog
        assertThat(
                ShareDirectoryIntentHelper.sanitizeDisplayPath(
                    "/storage/emulated/0/Documents\nFake Prompt"
                )
            )
            .isEqualTo("/storage/emulated/0/Documents Fake Prompt")

        assertThat(
                ShareDirectoryIntentHelper.sanitizeDisplayPath(
                    "/storage/emulated/0/Documents\rFake Prompt"
                )
            )
            .isEqualTo("/storage/emulated/0/Documents Fake Prompt")

        assertThat(
                ShareDirectoryIntentHelper.sanitizeDisplayPath(
                    "/storage/emulated/0/Documents\r\nFake Prompt\nLine 2"
                )
            )
            .isEqualTo("/storage/emulated/0/Documents  Fake Prompt Line 2")
    }

    @Test
    fun testSanitizeDisplayPath_emptyString() {
        assertThat(ShareDirectoryIntentHelper.sanitizeDisplayPath("")).isEmpty()
    }
}
