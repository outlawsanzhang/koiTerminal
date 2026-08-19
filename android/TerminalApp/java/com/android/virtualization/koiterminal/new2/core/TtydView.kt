/*
 * Copyright (C) 2025 The Android Open Source Project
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
import android.content.res.Configuration
import android.graphics.fonts.FontStyle
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import com.android.virtualization.koiterminal.CertificateUtils
import com.android.virtualization.koiterminal.Constants
import com.android.virtualization.koiterminal.TerminalView
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import java.net.MalformedURLException
import java.net.URL
import java.security.cert.X509Certificate
import kotlin.math.roundToInt

// This is so that TtydView, ConsoleView, and TtyCView all share the same API that will be used by TerminalScreen.kt
sealed interface TtyView {
    var onTerminalReady: (() -> Unit)?
    var onTerminalDisconnected: (() -> Unit)?
    var onSessionDiscard: (() -> Unit)?
    var onTitleChanged: ((String) -> Unit)?
    var onKeyProcessed: (() -> Unit)?
    var onShortcutDetected: ((KeyEvent) -> Unit)?
    fun showSoftInput()
    fun hideSoftInput()

    fun asView(): View =
        when (this) {
            is TtydView -> { this as View }
            is TtyCView -> { this as View }
            is ConsoleView -> { this as View }
        }

    fun disableCtrlKey()
    fun enableCtrlKey()
    fun mapCtrlKey()
    fun disableShiftKey() {}
    fun enableShiftKey() {}
    fun disableAltKey() {}
    fun enableAltKey() {}
    fun onResume()
    fun onPause()
}

class TtydView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TerminalView(context, attrs), TtyView {

    private val autofocusFix: String = readAssetAsString(context, "js/autofocus_fix.js")

    override var onShortcutDetected: ((KeyEvent) -> Unit)? = null
    override var onTerminalReady: (() -> Unit)? = null
    override var onTerminalDisconnected: (() -> Unit)? = null
    override var onSessionDiscard: (() -> Unit)? = null
    var showError: (() -> Unit)? = null
    override var onTitleChanged: ((String) -> Unit)? = null
    var onCommandInjected: ((Boolean) -> Unit)? = null
    override var onKeyProcessed: (() -> Unit)? = null
    var onFontSizeChanged: ((Int) -> Unit)? = null
    var onFontSizeResetRequested: (() -> Unit)? = null
    private var preferredFontSize = DEFAULT_FONT_SIZE
    private var isManualZoom = false
    private var fontSize = (context.resources.configuration.fontScale * preferredFontSize).toInt()
    private var isTerminalReady = false

    fun isTerminalReady(): Boolean = isTerminalReady

    private val scaleGestureDetector =
        ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (Math.abs(detector.scaleFactor - 1.0f) < 0.1f) {
                        return false
                    }
                    if (detector.scaleFactor > 1.0f) {
                        if (fontSize < SettingsViewModel.MAX_FONT_SIZE) {
                            fontSize++
                            updateFontSize()
                            notifyFontSizeChanged()
                        }
                    } else {
                        if (fontSize > SettingsViewModel.MIN_FONT_SIZE) {
                            fontSize--
                            updateFontSize()
                            notifyFontSizeChanged()
                        }
                    }
                    return true
                }
            },
        )

    init {
        settings.domStorageEnabled = true
        settings.javaScriptEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.textZoom = 100

        addJavascriptInterface(
            object {
                @android.webkit.JavascriptInterface
                fun onTerminalReady() {
                    isTerminalReady = true
                    Handler(Looper.getMainLooper()).post {
                        propagateResize()
                        this@TtydView.onTerminalReady?.invoke()
                    }
                }

                @android.webkit.JavascriptInterface
                fun onTerminalDisconnected() {
                    isTerminalReady = false
                    Handler(Looper.getMainLooper()).post {
                        this@TtydView.onTerminalDisconnected?.invoke()
                    }
                }

                @android.webkit.JavascriptInterface
                fun onKeyProcessed() {
                    Handler(Looper.getMainLooper()).post { this@TtydView.onKeyProcessed?.invoke() }
                }

                @android.webkit.JavascriptInterface
                fun closeTab() {
                    Handler(Looper.getMainLooper()).post {
                        this@TtydView.onSessionDiscard?.invoke()
                    }
                }

                @android.webkit.JavascriptInterface
                fun showError() {
                    isTerminalReady = false
                    Handler(Looper.getMainLooper()).post { this@TtydView.showError?.invoke() }
                }

                /**
                 * Architectural Design Decision:
                 * 1. Why match shortcuts here instead of delegating to the UI screen layer?
                 *     - xterm.js intercepts all key events to pipe them into the guest OS linux
                 *       socket.
                 *     - To prevent shortcut keys from leaking into the guest OS (or preventing
                 *       essential linux keys like Ctrl+C/D/Z from being accidentally blocked), we
                 *       must decide synchronously right here whether to trigger e.preventDefault()
                 *       in the JS DOM renderer.
                 * 2. Why use onShortcutDetected callback instead of executing
                 *    ShortcutHandler.dispatch directly?
                 *     - This TtydView is instantiated using a detached WindowContext (not a
                 *       ComponentActivity) to correctly compute display metrics. Thus, calling
                 *       context.getActivity() returns null, and accessing Activity ViewModels from
                 *       this JSBridge thread throws an IllegalStateException.
                 *     - Delegating the actual action dispatch to the upper Compose layer
                 *       (TerminalScreen) ensures perfect thread safety and clean separation of
                 *       concerns.
                 */
                @android.webkit.JavascriptInterface
                fun onInterceptKey(
                    keyCode: Int,
                    key: String,
                    ctrl: Boolean,
                    shift: Boolean,
                    alt: Boolean,
                ): Boolean {
                    val manager = ShortcutManager.getInstance(context)
                    val combo = KeyCombination.fromJavascriptKey(keyCode, key, ctrl, shift, alt)

                    var matchedAction: ShortcutAction? = null
                    ShortcutScope.values().forEach { scope ->
                        if (matchedAction == null) {
                            matchedAction =
                                manager.entries.value
                                    .filter { it.action.scope == scope }
                                    .firstOrNull { it.activeKey == combo }
                                    ?.action
                        }
                    }

                    if (matchedAction != null) {
                        val event =
                            KeyEvent(
                                0,
                                0,
                                KeyEvent.ACTION_DOWN,
                                combo.keyCode,
                                0,
                                (if (ctrl) KeyEvent.META_CTRL_MASK else 0) or
                                    (if (shift) KeyEvent.META_SHIFT_MASK else 0) or
                                    (if (alt) KeyEvent.META_ALT_MASK else 0),
                            )
                        post { onShortcutDetected?.invoke(event) }
                        return true
                    }
                    return false
                }

                @android.webkit.JavascriptInterface
                fun onCommandInjected(success: Boolean) {
                    post {
                        val callback = onCommandInjected
                        onCommandInjected = null
                        callback?.invoke(success)
                    }
                }
            },
            "TerminalApp",
        )
        webViewClient = TtydWebViewClient()
        layoutParams =
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(android.graphics.Color.BLACK)

        enableJavascriptConsoleDebug()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleGestureDetector.onTouchEvent(event)
        return super.onTouchEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val displayScale = getDisplayScaleFactor()
        val newFontSize =
            if (isManualZoom) {
                (preferredFontSize * displayScale).toInt()
            } else {
                (preferredFontSize * newConfig.fontScale * displayScale).toInt()
            }
        if (fontSize != newFontSize) {
            fontSize = newFontSize
            updateFontSize()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_EQUALS,
                KeyEvent.KEYCODE_PLUS -> {
                    if (fontSize < SettingsViewModel.MAX_FONT_SIZE) {
                        fontSize++
                        updateFontSize()
                        notifyFontSizeChanged()
                    }
                    return true
                }
                KeyEvent.KEYCODE_MINUS -> {
                    if (fontSize > SettingsViewModel.MIN_FONT_SIZE) {
                        fontSize--
                        updateFontSize()
                        notifyFontSizeChanged()
                    }
                    return true
                }
                KeyEvent.KEYCODE_0 -> {
                    onFontSizeResetRequested?.invoke()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    fun setTheme(theme: TerminalTheme) {
        val themeJs = theme.toJsObject()
        evaluateJavascript("if (window.term) { term.options.theme = $themeJs; }", null)
    }

    fun setFontFamily(fontFamily: String) {
        val escaped = fontFamily.replace("'", "\\'")
        evaluateJavascript(
            "if (window.TerminalApp_loadFonts) { window.TerminalApp_loadFonts('$escaped'); }",
            null,
        )
    }

    fun injectLocalFont(fontName: String, base64Data: String, format: String) {
        val escaped = fontName.replace("'", "\\'")
        evaluateJavascript(
            "if (window.TerminalApp_injectLocalFont) { window.TerminalApp_injectLocalFont('$escaped', '$base64Data', '$format'); }",
            null,
        )
    }

    fun setPreferredFontSize(preferredSize: Int, isManualZoom: Boolean) {
        val coerced =
            preferredSize.coerceIn(SettingsViewModel.MIN_FONT_SIZE, SettingsViewModel.MAX_FONT_SIZE)
        this.preferredFontSize = coerced
        this.isManualZoom = isManualZoom
        val displayScale = getDisplayScaleFactor()

        val newFontSize =
            if (isManualZoom) {
                (coerced * displayScale).toInt()
            } else {
                val fontScale = context.resources.configuration.fontScale
                (coerced * fontScale * displayScale).toInt()
            }

        if (this.fontSize != newFontSize) {
            this.fontSize = newFontSize
            updateFontSize()
        }
    }

    private fun getDisplayScaleFactor(): Float {
        val d = display ?: return 1.0f
        return if (d.displayId != android.view.Display.DEFAULT_DISPLAY) {
            1.2f
        } else {
            1.0f
        }
    }

    private fun notifyFontSizeChanged() {
        val displayScale = getDisplayScaleFactor()
        val preferredSize = (fontSize / displayScale).roundToInt()
        onFontSizeChanged?.invoke(preferredSize)
    }

    private fun updateFontSize() {
        evaluateJavascript(
            "term.options.fontSize = $fontSize; window.dispatchEvent(new Event('resize'));",
            null,
        )
    }

    private fun propagateResize() {
        evaluateJavascript("if (window.term) { window.dispatchEvent(new Event('resize')); }", null)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            post { propagateResize() }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            post { propagateResize() }
        }
    }

    fun load(terminalAddress: TerminalAddress) {
        val ssl = terminalAddress.key.isNullOrEmpty()
        val url = getTerminalServiceUrl(terminalAddress, ssl)
        Log.d("TtydView", "Loading URL: ${url.toString()}")

        terminalAddress.key?.let { key ->
            val cookieManager = android.webkit.CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setCookie(url.toString(), "access_token=$key")
            cookieManager.flush()
        }

        loadUrl(url.toString())
    }

    /**
     * Executes a terminal command by injecting JavaScript into the WebView.
     *
     * Note: This relies on polling the xterm.js buffer to detect if the guest shell prompt (e.g.,
     * droid@, debian:, or $ ) is ready. Polling is necessary because executing commands before the
     * shell is fully interactive can cause input characters to be lost.
     *
     * TODO(b/527325841): Implement a more robust guest-to-host handshake channel rather than string
     *   matching.
     */
    fun executeCommand(command: String) {
        val escaped = command.replace("'", "\\'")
        val js =
            """
            (function() {
                var cmd = '$escaped';
                var retries = 0;
                var maxRetries = 150; // 30 seconds limit
                function trySend() {
                    if (window.ttydSocket && window.ttydSocket.readyState === WebSocket.OPEN) {
                        var hasPrompt = false;
                        try {
                            if (window.term && window.term.buffer && window.term.buffer.active) {
                                var buffer = window.term.buffer.active;
                                for (var i = 0; i < buffer.length; i++) {
                                    var line = buffer.getLine(i);
                                    if (line) {
                                        var text = line.translateToString(true);
                                        if (text.indexOf("droid@") !== -1 || text.indexOf("debian:") !== -1 || text.indexOf("$ ") !== -1) {
                                            hasPrompt = true;
                                            break;
                                        }
                                    }
                                }
                            }
                        } catch (e) {
                            console.error("Error checking xterm buffer: " + e);
                        }

                        if (hasPrompt) {
                            window.term.paste(cmd);
                            var helper = document.querySelector("textarea.xterm-helper-textarea");
                            if (helper) {
                                helper.dispatchEvent(new KeyboardEvent('keypress', {charCode: 13}));
                            }
                            console.log("Executed command via JS injection: " + cmd);
                            if (window.TerminalApp && window.TerminalApp.onCommandInjected) {
                                window.TerminalApp.onCommandInjected(true);
                            }
                        } else {
                            if (retries < maxRetries) {
                                retries++;
                                console.log("Shell prompt not ready yet, retrying (" + retries + "/" + maxRetries + ") in 200ms...");
                                setTimeout(trySend, 200);
                            } else {
                                console.error("Timed out waiting for shell prompt. Sending anyway as fallback.");
                                window.term.paste(cmd);
                                var helper = document.querySelector("textarea.xterm-helper-textarea");
                                if (helper) {
                                    helper.dispatchEvent(new KeyboardEvent('keypress', {charCode: 13}));
                                }
                                if (window.TerminalApp && window.TerminalApp.onCommandInjected) {
                                    window.TerminalApp.onCommandInjected(false);
                                }
                            }
                        }
                    } else {
                        if (retries < maxRetries) {
                            retries++;
                            console.log("ttydSocket not open yet, retrying (" + retries + "/" + maxRetries + ") in 200ms...");
                            setTimeout(trySend, 200);
                        } else {
                            console.error("Timed out waiting for ttydSocket. Failed to execute command.");
                            if (window.TerminalApp && window.TerminalApp.onCommandInjected) {
                                window.TerminalApp.onCommandInjected(false);
                            }
                        }
                    }
                }
                trySend();
            })();
        """
                .trimIndent()
        evaluateJavascript(js, null)
    }

    private fun getTerminalServiceUrl(terminalAddress: TerminalAddress, ssl: Boolean): URL? {
        val config = resources.configuration
        val a11yManager = context.getSystemService(AccessibilityManager::class.java)
        // TODO: Always enable screenReaderMode (b/395845063)
        val query =
            ("?fontSize=" +
                (config.fontScale * DEFAULT_FONT_SIZE).toInt() +
                "&fontWeight=" +
                (FontStyle.FONT_WEIGHT_NORMAL + config.fontWeightAdjustment) +
                "&fontWeightBold=" +
                (FontStyle.FONT_WEIGHT_BOLD + config.fontWeightAdjustment) +
                "&screenReaderMode=" +
                a11yManager.isEnabled +
                "&disableResizeOverlay=true" +
                "&fontFamily=monospace" +
                // Use DOM renderer to ensure sharp text and proper anti-aliasing on all displays,
                // especially on external monitors where the default canvas renderer might produce
                // blurry output due to scaling or density mismatches.
                "&rendererType=dom")

        try {
            return URL(
                if (ssl) "https" else "http",
                terminalAddress.ipAddress,
                terminalAddress.port,
                query,
            )
        } catch (e: MalformedURLException) {
            // this cannot happen
            return null
        }
    }

    override fun onCheckIsTextEditor(): Boolean {
        return true
    }

    private fun enableJavascriptConsoleDebug() {
        webChromeClient =
            object : WebChromeClient() {
                override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                    Log.d("TTYD", "${msg?.message()}")
                    return true
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    super.onReceivedTitle(view, title)
                    title?.let { originalTitle ->
                        val displayedTitle = originalTitle.substringBeforeLast(" | ")
                        onTitleChanged?.invoke(displayedTitle)
                    }
                }
            }
    }

    private inner class TtydWebViewClient : WebViewClient() {
        private var connectionRetryCount = 0
        private val maxConnectionRetries = 10
        private val retryDelayMs = 500L

        override fun onPageStarted(
            view: WebView?,
            url: String?,
            favicon: android.graphics.Bitmap?,
        ) {
            super.onPageStarted(view, url, favicon)
            if (!isDocumentStartScriptSupported) {
                // DOCUMENT_START_SCRIPT not supported, injecting interceptor in onPageStarted
                injectWebSocketInterceptor()
            }
        }

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
        ): Boolean {
            val intent = Intent(Intent.ACTION_VIEW, request?.url)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // Sanitize the Intent, ensuring web pages can not bypass browser security (only access
            // to BROWSABLE activities).
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
            intent.setComponent(null)
            // Intent Selectors allow intents to bypass the intent filter and potentially send apps
            // URIs they were not expecting to handle.
            intent.setSelector(null)
            context.startActivity(intent)
            return true
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            val pke = CertificateUtils.createOrGetKey()
            val certificates = arrayOf<X509Certificate>(pke.certificate as X509Certificate)
            request.proceed(pke.privateKey, certificates)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) {
            // ttyd uses self-signed certificate
            handler.proceed()
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            if (request.isForMainFrame) {
                Log.e(
                    "TtydWebViewClient",
                    "WebView MainFrame Error: ${error.errorCode} - ${error.description}",
                )
                if (
                    error.errorCode == WebViewClient.ERROR_CONNECT ||
                        error.errorCode == WebViewClient.ERROR_TIMEOUT
                ) {
                    if (connectionRetryCount < maxConnectionRetries) {
                        connectionRetryCount++
                        Log.i(
                            "TtydWebViewClient",
                            "Temporary connection failure. Retrying reload ($connectionRetryCount/$maxConnectionRetries) in ${retryDelayMs}ms...",
                        )
                        view.postDelayed({ view.reload() }, retryDelayMs)
                        return
                    }
                }

                if (
                    error.errorCode == WebViewClient.ERROR_HOST_LOOKUP ||
                        error.errorCode == WebViewClient.ERROR_CONNECT ||
                        error.errorCode == WebViewClient.ERROR_TIMEOUT ||
                        error.errorCode == WebViewClient.ERROR_BAD_URL
                ) {
                    this@TtydView.onTerminalDisconnected?.invoke()
                }
            }
            super.onReceivedError(view, request, error)
        }

        override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            connectionRetryCount = 0
            mapTouchToMouseEvent()
            applyTerminalDisconnectCallback()
            injectFontLoader()
            view.evaluateJavascript(JS_GLOBAL_KEY_HANDLER, null)

            // This connects almost immediately.
            val maxRetries = 50
            val retryDelay = Constants.adjustTimeout(100)
            val js =
                """
                (function() {
                    var notifyReady = function() {
                        window.term.focus();
                        window.TerminalApp.onTerminalReady();
                    };
                    var retryCount = $maxRetries;
                    var check = function() {
                        var xterm = document.querySelector('.terminal.xterm');
                        if (window.term && xterm) {
                            console.log("xterm found");
                            setTimeout(notifyReady, 500);
                        } else if (retryCount <= 0) {
                            console.log("xterm not found")
                            window.TerminalApp.showError();
                        } else {
                            retryCount--;
                            if (retryCount % 10 === 0) {
                                console.log("waiting for xterm... remaining retries " + retryCount);
                            }
                            setTimeout(check, $retryDelay);
                        }
                    };
                    check();
                })();
            """
            view.evaluateJavascript(js, null)
            view.evaluateJavascript(autofocusFix, null)
            view.post { propagateResize() }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        display?.let { d ->
            val lp = android.util.DisplayMetrics()
            d.getMetrics(lp)
            // Use logical density which represents the system's intended scaling for the display.
            setInitialScale((lp.density * 100).toInt())
        }
    }

    private fun Context.getActivity(): ComponentActivity? {
        var ctx = this
        while (ctx is android.content.ContextWrapper) {
            if (ctx is ComponentActivity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    companion object {
        private const val DEFAULT_FONT_SIZE = 13

        private const val JS_GLOBAL_KEY_HANDLER =
            """
            (function() {
                if (window.terminalAppKeyHandlerAttached) {
                    return;
                }
                window.addEventListener('keydown', function(e) {
                    var isFunctionKey = e.keyCode >= 112 && e.keyCode <= 123;
                    if (e.ctrlKey || e.altKey || isFunctionKey) {
                        var code = e.keyCode;
                        var key = e.key;
                        var ctrl = e.ctrlKey;
                        var shift = e.shiftKey;
                        var alt = e.altKey;
                        if (window.TerminalApp.onInterceptKey(code, key, ctrl, shift, alt)) {
                            e.preventDefault();
                            e.stopPropagation();
                        }
                    }
                }, true);
                window.addEventListener('keyup', function(e) {
                    window.TerminalApp.onKeyProcessed();
                }, true);
                window.terminalAppKeyHandlerAttached = true;
            })();
        """
    }
}
