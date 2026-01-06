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

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserHandle
import androidx.annotation.VisibleForTesting
import java.util.Locale

/**
 * Verifies whether a given [Uri] is safe to be accessed by TerminalApp on behalf of a [callingUid].
 *
 * This verifier protects against:
 * - **Confused Deputy attacks**: Preventing an external app from tricking TerminalApp into reading
 *   URIs that the external app itself cannot access (including TerminalApp's own internal
 *   providers).
 * - **URI Spoofing attacks**: Preventing malicious URIs (e.g. `user:pass@host`, `10@att@auth`) from
 *   bypassing authority checks.
 * - **Cross-User / Work Profile DLP leaks**: Enforcing strict UID matching and resolving
 *   `ContentProvider`s within the caller's [UserHandle].
 * - **Variant Brittleness**: Dynamically resolving provider ownership via [PackageManager] instead
 *   of hardcoding package names or authorities.
 */
object SourceUriVerifier {

    sealed interface VerificationResult {
        data object Approved : VerificationResult

        data class Rejected(val reason: String) : VerificationResult

        /** Convenience property for boolean checks. */
        val isApproved: Boolean
            get() = this is Approved
    }

    /**
     * Parsed URI attributes containing the extracted authority and the explicit `userId` (if any).
     */
    internal data class ParsedUri(val authority: String, val uriUserId: Int?)

    /**
     * Verifies if [uri] is safe for TerminalApp to read when requested by [callingUid].
     *
     * @param context The [Context] used to query [PackageManager] and check URI permissions.
     * @param uri The [Uri] to verify.
     * @param callingUid The UID of the app requesting the operation.
     * @return [VerificationResult.Approved] if safe, or [VerificationResult.Rejected] with a
     *   reason.
     */
    fun verify(context: Context, uri: Uri?, callingUid: Int): VerificationResult {
        // 1. Basic attribute guards (null, INVALID_UID, scheme, authority, userId spoofing)
        val (parsedUri, guardResult) = validateAndExtractUri(uri, callingUid)
        if (guardResult != null) {
            return guardResult
        }
        val (authority, uriUserId) = parsedUri!!

        val myUid = Process.myUid()
        val contextUser = context.user
        val callingUser = UserHandle.getUserHandleForUid(callingUid)
        // The user that ContentResolver will actually target when opening this URI.
        // If no userId is specified in the URI, ContentResolver defaults to contextUser.
        val uriUser = uriUserId?.let { UserHandle.of(it) } ?: contextUser

        // 2. Cross-User DLP Guard: Enforce that the URI's target user matches the caller's user.
        // An external caller in User 10 must NEVER be allowed to target User 0 (either implicitly
        // by omitting the userId prefix or explicitly via '0@authority').
        if (callingUid != myUid && uriUser != callingUser) {
            return VerificationResult.Rejected(
                "Cross-user URI mismatch: caller is in user ${callingUser.identifier} " +
                    "but URI targets user ${uriUser.identifier} (URI: $uri)"
            )
        }

        // 3. TerminalApp User Guard: If TerminalApp does not have INTERACT_ACROSS_USERS,
        // it cannot read URIs in other users even if the caller is in that user.
        if (callingUser != contextUser && !hasInteractAcrossUsersPermission(context)) {
            return VerificationResult.Rejected(
                "TerminalApp in user ${contextUser.identifier} cannot access URI in user " +
                    "${callingUser.identifier} without INTERACT_ACROSS_USERS permission"
            )
        }

        // 4. Decision tree based on callingUid
        return if (callingUid == myUid) {
            // Branch A: TerminalApp itself is the caller.
            // TerminalApp is allowed to read its own ContentProviders unconditionally.
            // For external ContentProviders, TerminalApp must hold a valid URI grant.
            if (isTerminalAppProvider(context, authority, myUid)) {
                VerificationResult.Approved
            } else {
                verifyUriPermission(
                    context,
                    uri!!,
                    myUid,
                    "TerminalApp does not have read permission for URI: $uri",
                )
            }
        } else {
            // Branch B: An external app is the caller.
            // External apps are NEVER allowed to ask TerminalApp to read TerminalApp's own internal
            // ContentProviders (Confused Deputy guard).
            if (isTerminalAppProvider(context, authority, myUid)) {
                VerificationResult.Rejected(
                    "External UID $callingUid cannot request TerminalApp's internal URI: $uri"
                )
            } else if (isCallerProviderOwner(context, authority, callingUid)) {
                // The calling app owns the ContentProvider in callingUser -> Approved
                VerificationResult.Approved
            } else {
                // The calling app does not own the ContentProvider -> Check for an explicit URI
                // grant
                verifyUriPermission(
                    context,
                    uri!!,
                    callingUid,
                    "Calling UID $callingUid does not have read permission for URI: $uri",
                )
            }
        }
    }

    // =========================================================================
    // Decomposed Helper Methods (internal & @VisibleForTesting)
    // =========================================================================

    /**
     * Validates basic URI attributes, extracts the clean authority, and parses the `userId` prefix.
     *
     * Protects against:
     * - `user:pass@host` spoofing
     * - `10@att@auth` (multiple `@`s)
     * - Malformed `userId` prefixes (e.g. `010@auth`, `-1@auth`, `9999999999999@auth`)
     *
     * @return A [Pair] of `(parsedUri, rejectionResult)`. If `rejectionResult` is non-null, the URI
     *   is rejected.
     */
    @VisibleForTesting
    internal fun validateAndExtractUri(
        uri: Uri?,
        callingUid: Int,
    ): Pair<ParsedUri?, VerificationResult.Rejected?> {
        if (uri == null) {
            return Pair(null, VerificationResult.Rejected("URI is null"))
        }

        if (callingUid == Process.INVALID_UID) {
            return Pair(null, VerificationResult.Rejected("Calling UID is INVALID_UID (-1)"))
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "content") {
            return Pair(
                null,
                VerificationResult.Rejected(
                    "Unsupported URI scheme '$scheme'; only 'content' is allowed"
                ),
            )
        }

        val rawAuthority = uri.authority
        if (rawAuthority.isNullOrEmpty()) {
            return Pair(null, VerificationResult.Rejected("URI authority is missing or empty"))
        }

        // Handle userId@authority syntax safely
        val parts = rawAuthority.split('@')
        val (authority, uriUserId) =
            when (parts.size) {
                1 -> Pair(parts[0], null)
                2 -> {
                    val userIdStr = parts[0]
                    // Validate that userIdStr is a valid, non-negative integer without leading
                    // zeros
                    val userId = userIdStr.toIntOrNull()
                    if (
                        userId == null ||
                            userId < 0 ||
                            (userIdStr.length > 1 && userIdStr.startsWith('0'))
                    ) {
                        return Pair(
                            null,
                            VerificationResult.Rejected(
                                "Invalid userId prefix '$userIdStr' in authority '$rawAuthority'"
                            ),
                        )
                    }
                    Pair(parts[1], userId)
                }
                else -> {
                    return Pair(
                        null,
                        VerificationResult.Rejected(
                            "Malformed authority '$rawAuthority' contains multiple '@' characters"
                        ),
                    )
                }
            }

        if (authority.isEmpty()) {
            return Pair(null, VerificationResult.Rejected("Extracted authority is empty"))
        }

        return Pair(ParsedUri(authority, uriUserId), null)
    }

    /** Checks if [authority] belongs to a [ContentProvider] owned by TerminalApp itself. */
    @VisibleForTesting
    internal fun isTerminalAppProvider(
        context: Context,
        authority: String,
        myUid: Int = Process.myUid(),
    ): Boolean {
        return isProviderOwnedBy(context, authority, myUid)
    }

    /** Checks if [authority] belongs to a [ContentProvider] owned by [callingUid]. */
    @VisibleForTesting
    internal fun isCallerProviderOwner(
        context: Context,
        authority: String,
        callingUid: Int,
    ): Boolean {
        return isProviderOwnedBy(context, authority, callingUid)
    }

    /**
     * Checks if [authority] belongs to a [ContentProvider] owned by [targetUid].
     *
     * Uses `createContextAsUser()` to resolve the `ContentProvider` in [targetUid]'s [UserHandle],
     * ensuring correct resolution in multi-user / Work Profile / Private Space environments.
     */
    @VisibleForTesting
    internal fun isProviderOwnedBy(context: Context, authority: String, targetUid: Int): Boolean {
        return try {
            val targetUser = UserHandle.getUserHandleForUid(targetUid)
            // Optimization: Reuse context if targetUser is the same as the current context's user
            val userContext =
                if (targetUser == context.user) {
                    context
                } else {
                    context.createContextAsUser(targetUser, 0)
                }
            val pm = userContext.packageManager

            val providerInfo =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION") pm.resolveContentProvider(authority, 0)
                }
            providerInfo?.applicationInfo?.uid == targetUid
        } catch (e: Exception) {
            false
        }
    }

    /** Checks if [uid] has an active `READ` URI permission grant for [uri]. */
    @VisibleForTesting
    internal fun hasUriPermission(context: Context, uri: Uri, uid: Int): Boolean {
        return try {
            context.checkUriPermission(
                uri,
                /* pid= */ -1,
                uid,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    private fun verifyUriPermission(
        context: Context,
        uri: Uri,
        uid: Int,
        rejectionReason: String,
    ): VerificationResult {
        return if (hasUriPermission(context, uri, uid)) {
            VerificationResult.Approved
        } else {
            VerificationResult.Rejected(rejectionReason)
        }
    }

    private fun hasInteractAcrossUsersPermission(context: Context): Boolean {
        return try {
            context.checkSelfPermission(android.Manifest.permission.INTERACT_ACROSS_USERS) ==
                PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(
                    android.Manifest.permission.INTERACT_ACROSS_USERS_FULL
                ) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    // =========================================================================
    // Public Entrypoints
    // =========================================================================

    /** Returns `true` if [uri] is safe to be accessed by TerminalApp on behalf of [callingUid]. */
    fun isSourceUriSafe(context: Context, uri: Uri?, callingUid: Int): Boolean {
        return verify(context, uri, callingUid).isApproved
    }

    /**
     * Validates that [uri] is safe to be accessed by TerminalApp on behalf of [callingUid].
     *
     * @throws SecurityException if the URI is rejected.
     */
    fun validateSourceUri(context: Context, uri: Uri?, callingUid: Int) {
        val result = verify(context, uri, callingUid)
        if (result is VerificationResult.Rejected) {
            throw SecurityException("Source URI verification failed: ${result.reason}")
        }
    }
}
