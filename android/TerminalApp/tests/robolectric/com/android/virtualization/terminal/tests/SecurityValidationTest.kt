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

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.virtualization.koiterminal.new2.core.SourceUriVerifier
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.spy

@RunWith(AndroidJUnit4::class)
class SecurityValidationTest {
    private lateinit var context: Context
    private lateinit var mockPackageManager: PackageManager

    private val myUid = Process.myUid()
    private val externalUid = myUid + 1000

    private val internalAuthority = "com.android.virtualization.terminal.provider"
    private val externalAuthority = "com.external.app.provider"

    @Before
    fun setUp() {
        val realContext = ApplicationProvider.getApplicationContext<Context>()
        mockPackageManager = spy(realContext.packageManager)
        context = spy(realContext)
        doReturn(mockPackageManager).`when`(context).packageManager

        // Register internal provider owned by TerminalApp
        val internalProvider =
            ProviderInfo().apply {
                authority = internalAuthority
                applicationInfo = ApplicationInfo().apply { uid = myUid }
            }
        doReturn(internalProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(eq(internalAuthority), anyInt())
        doReturn(internalProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(
                eq(internalAuthority),
                any(PackageManager.ComponentInfoFlags::class.java),
            )

        // Register external provider owned by externalUid
        val externalProvider =
            ProviderInfo().apply {
                authority = externalAuthority
                applicationInfo = ApplicationInfo().apply { uid = externalUid }
            }
        doReturn(externalProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(eq(externalAuthority), anyInt())
        doReturn(externalProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(
                eq(externalAuthority),
                any(PackageManager.ComponentInfoFlags::class.java),
            )
    }

    // =========================================================================
    // 1. Basic Guard Tests
    // =========================================================================

    @Test
    fun verify_nullUri_returnsRejected() {
        val result = SourceUriVerifier.verify(context, null, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        assertThat(result.isApproved).isFalse()
    }

    @Test
    fun verify_invalidUid_returnsRejected() {
        val uri = Uri.parse("content://$externalAuthority/file")
        val result = SourceUriVerifier.verify(context, uri, Process.INVALID_UID)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
    }

    @Test
    fun verify_nonContentScheme_returnsRejected() {
        val invalidUris =
            listOf(
                "file:///sdcard/test.txt",
                "file:///data/user/0/com.android.virtualization.koiterminal/shared_prefs/prefs.xml",
                "http://example.com/file.txt",
                "https://example.com/file.txt",
                "android-terminal://start?cmd=ls",
            )

        for (uriString in invalidUris) {
            val uri = Uri.parse(uriString)
            val result = SourceUriVerifier.verify(context, uri, externalUid)
            assertThat(result)
                .isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
            val rejected = result as SourceUriVerifier.VerificationResult.Rejected
            assertThat(rejected.reason).contains("only 'content' is allowed")
        }
    }

    @Test
    fun verify_emptyAuthority_returnsRejected() {
        val uri = Uri.parse("content:///path/to/file")
        val result = SourceUriVerifier.verify(context, uri, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
    }

    // =========================================================================
    // 2. Confused Deputy Protection Tests
    // =========================================================================

    @Test
    fun verify_internalProvider_approvedForTerminalApp() {
        val uri = Uri.parse("content://$internalAuthority/doc")
        val result = SourceUriVerifier.verify(context, uri, myUid)
        assertThat(result).isEqualTo(SourceUriVerifier.VerificationResult.Approved)
        assertThat(result.isApproved).isTrue()
    }

    @Test
    fun verify_internalProvider_rejectedForExternalCaller() {
        // External UIDs MUST NOT be allowed to ask TerminalApp to read TerminalApp's own internal
        // providers,
        // even if they claim to have a URI grant (Confused Deputy guard).
        val uri = Uri.parse("content://$internalAuthority/doc")
        val result = SourceUriVerifier.verify(context, uri, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("cannot request TerminalApp's internal URI")
    }

    // =========================================================================
    // 3. Provider Ownership & URI Grant Tests
    // =========================================================================

    @Test
    fun verify_externalProviderOwnedByCaller_approved() {
        val uri = Uri.parse("content://$externalAuthority/doc")
        val result = SourceUriVerifier.verify(context, uri, externalUid)
        assertThat(result).isEqualTo(SourceUriVerifier.VerificationResult.Approved)
    }

    @Test
    fun verify_externalProviderNotOwnedByCaller_withoutPermission_rejected() {
        val thirdPartyAuthority = "com.thirdparty.provider"
        val thirdPartyProvider =
            ProviderInfo().apply {
                authority = thirdPartyAuthority
                applicationInfo = ApplicationInfo().apply { uid = externalUid + 1 }
            }
        doReturn(thirdPartyProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(eq(thirdPartyAuthority), anyInt())
        doReturn(thirdPartyProvider)
            .`when`(mockPackageManager)
            .resolveContentProvider(
                eq(thirdPartyAuthority),
                any(PackageManager.ComponentInfoFlags::class.java),
            )
        val uri = Uri.parse("content://$thirdPartyAuthority/doc")
        doReturn(PackageManager.PERMISSION_DENIED)
            .`when`(context)
            .checkUriPermission(eq(uri), anyInt(), anyInt(), anyInt())

        val result = SourceUriVerifier.verify(context, uri, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("does not have read permission")
    }

    // =========================================================================
    // 4. URI Spoofing & Authority Parsing Tests
    // =========================================================================

    @Test
    fun verify_uriSpoofingAttempt_rejected() {
        // Attacker tries to spoof internal authority using user:pass@host syntax
        val spoofedUri = Uri.parse("content://$externalAuthority@$internalAuthority/doc")
        val result = SourceUriVerifier.verify(context, spoofedUri, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
    }

    @Test
    fun verify_multipleAtCharacters_rejected() {
        val malformedUri = Uri.parse("content://10@att@$externalAuthority/doc")
        val result = SourceUriVerifier.verify(context, malformedUri, externalUid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("multiple '@' characters")
    }

    @Test
    fun verify_invalidUserIdPrefix_rejected() {
        val invalidUserIdUris =
            listOf(
                "content://-1@$externalAuthority/doc",
                "content://010@$externalAuthority/doc",
                "content://abc@$externalAuthority/doc",
                "content://99999999999999999999@$externalAuthority/doc",
            )

        for (uriString in invalidUserIdUris) {
            val uri = Uri.parse(uriString)
            val result = SourceUriVerifier.verify(context, uri, externalUid)
            assertThat(result)
                .isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
            val rejected = result as SourceUriVerifier.VerificationResult.Rejected
            assertThat(rejected.reason).contains("Invalid userId prefix")
        }
    }

    // =========================================================================
    // 5. Public Entrypoint Tests
    // =========================================================================

    @Test
    fun isSourceUriSafe_wrapper() {
        val validUri = Uri.parse("content://$externalAuthority/doc")
        val invalidUri = Uri.parse("file:///sdcard/test.txt")

        assertThat(SourceUriVerifier.isSourceUriSafe(context, validUri, externalUid)).isTrue()
        assertThat(SourceUriVerifier.isSourceUriSafe(context, invalidUri, externalUid)).isFalse()
    }

    @Test
    fun validateSourceUri_wrapper() {
        val validUri = Uri.parse("content://$externalAuthority/doc")
        val invalidUri = Uri.parse("file:///sdcard/test.txt")

        // Should not throw for valid URI
        SourceUriVerifier.validateSourceUri(context, validUri, externalUid)

        // Should throw SecurityException for invalid URI
        assertThrows(SecurityException::class.java) {
            SourceUriVerifier.validateSourceUri(context, invalidUri, externalUid)
        }
    }

    // =========================================================================
    // 6. Cross-User / Work Profile DLP Leak Tests
    // =========================================================================

    @Test
    fun verify_crossUser_externalCallerUser10_implicitUser0Uri_rejected() {
        val user10Uid = 10 * 100000 + 10123 // UID in User 10
        val uri = Uri.parse("content://$externalAuthority/doc")

        val result = SourceUriVerifier.verify(context, uri, user10Uid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("Cross-user URI mismatch")
    }

    @Test
    fun verify_crossUser_externalCallerUser10_explicitUser0Uri_rejected() {
        val user10Uid = 10 * 100000 + 10123
        val uri = Uri.parse("content://0@$externalAuthority/doc")

        val result = SourceUriVerifier.verify(context, uri, user10Uid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("Cross-user URI mismatch")
    }

    @Test
    fun verify_crossUser_externalCallerUser0_explicitUser10Uri_rejected() {
        val user0Uid = 10123 // UID in User 0
        val uri = Uri.parse("content://10@$externalAuthority/doc")

        val result = SourceUriVerifier.verify(context, uri, user0Uid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("Cross-user URI mismatch")
    }

    @Test
    fun verify_crossUser_externalCallerUser10_matchingUser10Uri_withoutInteractPermission_rejected() {
        val user10Uid = 10 * 100000 + 10123
        val uri = Uri.parse("content://10@$externalAuthority/doc")

        val result = SourceUriVerifier.verify(context, uri, user10Uid)
        assertThat(result).isInstanceOf(SourceUriVerifier.VerificationResult.Rejected::class.java)
        val rejected = result as SourceUriVerifier.VerificationResult.Rejected
        assertThat(rejected.reason).contains("without INTERACT_ACROSS_USERS permission")
    }
}
