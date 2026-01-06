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

import com.android.virtualization.koiterminal.GuestPathSanitizer
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class GuestPathSanitizerTest {

    @Test
    fun testSanitize_validRelativePaths() {
        assertThat(GuestPathSanitizer.sanitize("test.txt")).isEqualTo("/home/droid/test.txt")
        assertThat(GuestPathSanitizer.sanitize("dir/sub/file.sh"))
            .isEqualTo("/home/droid/dir/sub/file.sh")
        assertThat(GuestPathSanitizer.sanitize("dir/./nested/../file.txt"))
            .isEqualTo("/home/droid/dir/file.txt")
        assertThat(GuestPathSanitizer.sanitize("sub/nested/..")).isEqualTo("/home/droid/sub")
        assertThat(GuestPathSanitizer.sanitize("..foo")).isEqualTo("/home/droid/..foo")
        assertThat(GuestPathSanitizer.sanitize("..bashrc")).isEqualTo("/home/droid/..bashrc")
        assertThat(GuestPathSanitizer.sanitize("dir/..gitignore"))
            .isEqualTo("/home/droid/dir/..gitignore")
        assertThat(GuestPathSanitizer.sanitize("file.txt ")).isEqualTo("/home/droid/file.txt ")
    }

    @Test
    fun testSanitize_absolutePaths_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("/home/droid/test.txt")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("/etc/shadow")
        }
    }

    @Test
    fun testSanitize_trailingSlashOrDot_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) { GuestPathSanitizer.sanitize("dir/") }
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("sub/nested/")
        }
        assertThrows(IllegalArgumentException::class.java) { GuestPathSanitizer.sanitize("dir/.") }
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("sub/nested/.")
        }
        assertThrows(IllegalArgumentException::class.java) { GuestPathSanitizer.sanitize(".") }
    }

    @Test
    fun testSanitize_traversalAttacks_throwsSecurityException() {
        assertThrows(SecurityException::class.java) { GuestPathSanitizer.sanitize("../etc/passwd") }
        assertThrows(SecurityException::class.java) {
            GuestPathSanitizer.sanitize("sub/../../etc/passwd")
        }
        assertThrows(SecurityException::class.java) { GuestPathSanitizer.sanitize("..") }
        assertThrows(SecurityException::class.java) { GuestPathSanitizer.sanitize("../") }
        assertThrows(SecurityException::class.java) { GuestPathSanitizer.sanitize("../.") }
        assertThrows(SecurityException::class.java) { GuestPathSanitizer.sanitize("dir/../../.") }
    }

    @Test
    fun testSanitize_blankOrEmpty_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) { GuestPathSanitizer.sanitize("") }
        assertThrows(IllegalArgumentException::class.java) { GuestPathSanitizer.sanitize("   ") }
    }

    @Test
    fun testSanitize_illegalCharacters_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("file\u0000name")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GuestPathSanitizer.sanitize("dir\\file.txt")
        }
    }

    @Test
    fun testIsValidSegmentName() {
        assertThat(GuestPathSanitizer.isValidSegmentName("normal_file.txt")).isTrue()
        assertThat(GuestPathSanitizer.isValidSegmentName("file with spaces.png")).isTrue()
        assertThat(GuestPathSanitizer.isValidSegmentName(".bashrc")).isTrue()

        assertThat(GuestPathSanitizer.isValidSegmentName("")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName(".")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName("..")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName("dir/file")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName("dir\\file")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName("file\u0000name")).isFalse()
        assertThat(GuestPathSanitizer.isValidSegmentName("file\u001Fname")).isFalse()
    }

    @Test
    fun testIsUnderHome() {
        assertThat(GuestPathSanitizer.isUnderHome("/home/droid")).isTrue()
        assertThat(GuestPathSanitizer.isUnderHome("/home/droid/files")).isTrue()
        assertThat(GuestPathSanitizer.isUnderHome("/home/droid/a/b/c.txt")).isTrue()

        assertThat(GuestPathSanitizer.isUnderHome("/home/droid2")).isFalse()
        assertThat(GuestPathSanitizer.isUnderHome("/etc/passwd")).isFalse()
        assertThat(GuestPathSanitizer.isUnderHome("/")).isFalse()
        assertThat(GuestPathSanitizer.isUnderHome("/home/droid/../etc/passwd")).isFalse()
        assertThat(GuestPathSanitizer.isUnderHome("/home/droid/a/../../etc/passwd")).isFalse()
    }
}
