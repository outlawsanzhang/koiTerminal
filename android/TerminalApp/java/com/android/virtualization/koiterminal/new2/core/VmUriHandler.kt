/*
 * Copyright 2026 The Android Open Source Project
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
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import com.android.virtualization.debian.aidl.IVmUrlResponseCallback
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Handles URI requests (e.g. opening URLs in an Android browser) from the Guest VM. */
class VmUriHandler private constructor(private val context: Context) {

    private val sharedPref: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _autoForwardUrls =
        MutableStateFlow(sharedPref.getBoolean(KEY_AUTO_FORWARD_URLS, false))
    val autoForwardUrls: StateFlow<Boolean> = _autoForwardUrls.asStateFlow()

    private val _urlForwarderPrompted =
        MutableStateFlow(sharedPref.getBoolean(KEY_URL_FORWARDER_PROMPTED, false))
    val urlForwarderPrompted: StateFlow<Boolean> = _urlForwarderPrompted.asStateFlow()

    private val sharedPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_AUTO_FORWARD_URLS -> {
                _autoForwardUrls.value = sharedPref.getBoolean(KEY_AUTO_FORWARD_URLS, false)
            }
            KEY_URL_FORWARDER_PROMPTED -> {
                _urlForwarderPrompted.value =
                    sharedPref.getBoolean(KEY_URL_FORWARDER_PROMPTED, false)
            }
        }
    }

    init {
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)
    }

    fun setUrlForwardingPreference(enabled: Boolean) {
        sharedPref
            .edit()
            .putBoolean(KEY_AUTO_FORWARD_URLS, enabled)
            .putBoolean(KEY_URL_FORWARDER_PROMPTED, true)
            .apply()
        _autoForwardUrls.value = enabled
        _urlForwarderPrompted.value = true
        resolveAllPending(enabled)
    }

    data class PendingUrlRequest(
        val url: String,
        val callback: IVmUrlResponseCallback,
        val deathRecipient: IBinder.DeathRecipient,
        val timeoutRunnable: Runnable,
        val isHandled: AtomicBoolean = AtomicBoolean(false),
    )

    private val pendingQueue = ConcurrentLinkedQueue<PendingUrlRequest>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Enqueues a pending URL request, enforcing capacity limits and DeathRecipient linking. */
    fun enqueuePendingRequest(url: String, callback: IVmUrlResponseCallback) {
        if (pendingQueue.size >= MAX_PENDING_URL_REQUESTS) {
            Log.w(TAG, "Pending URL request queue full, falling back to VM")
            sendResponseSafe(callback, false)
            return
        }

        val binder = callback.asBinder()
        val deathRecipient = IBinder.DeathRecipient {
            Log.d(TAG, "Guest died while awaiting URL forwarding prompt")
            removeRequest(callback, expire = false)
        }

        val timeoutRunnable = Runnable {
            Log.w(TAG, "URL prompt timed out after ${URL_PROMPT_TIMEOUT_MS}ms, falling back to VM")
            removeRequest(callback, expire = true)
        }

        val request = PendingUrlRequest(url, callback, deathRecipient, timeoutRunnable)

        try {
            binder.linkToDeath(deathRecipient, 0)
            pendingQueue.add(request)
            mainHandler.postDelayed(timeoutRunnable, URL_PROMPT_TIMEOUT_MS)
        } catch (e: RemoteException) {
            Log.e(TAG, "Failed to link death recipient for URL callback: ${e.javaClass.simpleName}")
            sendResponseSafe(callback, false)
        }
    }

    /** Resolves all pending requests when the user makes a selection in the onboarding dialog. */
    fun resolveAllPending(forwardToHost: Boolean) {
        while (true) {
            val request = pendingQueue.poll() ?: break
            mainHandler.removeCallbacks(request.timeoutRunnable)
            unlinkDeathRecipientSafe(request)
            val opened = if (forwardToHost) openUrlInternal(request.url) else false
            sendResponseSafe(request, opened)
        }
    }

    /** Clears all pending requests when DebianService stops or VM shuts down. */
    fun clearPendingRequests() {
        while (true) {
            val request = pendingQueue.poll() ?: break
            mainHandler.removeCallbacks(request.timeoutRunnable)
            unlinkDeathRecipientSafe(request)
            sendResponseSafe(request, false)
        }
    }

    /** Opens a URL immediately on the host browser without prompt queueing. */
    fun openUrlImmediately(url: String, callback: IVmUrlResponseCallback) {
        val opened = openUrlInternal(url)
        sendResponseSafe(callback, opened)
    }

    private fun openUrlInternal(url: String): Boolean {
        Log.i(TAG, "Opening URL forwarding request")
        return try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != SCHEME_HTTP && scheme != SCHEME_HTTPS) {
                Log.e(TAG, "Blocked non-web URI scheme")
                return false
            }
            val intent =
                Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open URL forwarding intent: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun removeRequest(callback: IVmUrlResponseCallback, expire: Boolean) {
        val iterator = pendingQueue.iterator()
        while (iterator.hasNext()) {
            val req = iterator.next()
            if (req.callback.asBinder() == callback.asBinder()) {
                mainHandler.removeCallbacks(req.timeoutRunnable)
                unlinkDeathRecipientSafe(req)
                iterator.remove()
                if (expire) {
                    sendResponseSafe(req, false)
                }
                break
            }
        }
    }

    private fun unlinkDeathRecipientSafe(request: PendingUrlRequest) {
        try {
            request.callback.asBinder().unlinkToDeath(request.deathRecipient, 0)
        } catch (ignored: Exception) {}
    }

    private fun sendResponseSafe(request: PendingUrlRequest, opened: Boolean) {
        if (request.isHandled.compareAndSet(false, true)) {
            try {
                request.callback.onUrlHandled(opened)
            } catch (e: RemoteException) {
                Log.e(TAG, "Failed to invoke URL response callback: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun sendResponseSafe(callback: IVmUrlResponseCallback, opened: Boolean) {
        try {
            callback.onUrlHandled(opened)
        } catch (e: RemoteException) {
            Log.e(TAG, "Failed to invoke URL response callback: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "VmUriHandler"
        const val PREFS_NAME = "terminal_settings"
        const val KEY_AUTO_FORWARD_URLS = "auto_forward_urls"
        const val KEY_URL_FORWARDER_PROMPTED = "url_forwarder_prompted"
        const val URL_PROMPT_TIMEOUT_MS = 55_000L
        const val MAX_PENDING_URL_REQUESTS = 10
        private const val SCHEME_HTTP = "http"
        private const val SCHEME_HTTPS = "https"

        @Volatile private var instance: VmUriHandler? = null

        fun getInstance(context: Context): VmUriHandler =
            instance
                ?: synchronized(this) {
                    instance ?: VmUriHandler(context.applicationContext).also { instance = it }
                }
    }
}
