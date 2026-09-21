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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.AttributeSet
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import com.android.virtualization.koiterminal.TerminalView
import com.android.virtualization.koiterminal.new2.core.VmController
import com.termux.view.TerminalView as TermuxView
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalViewClient
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties
import kotlin.concurrent.thread

class ConsoleView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TerminalView(context, attrs), TtyView {

    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var readThread: Thread? = null

    override var onTerminalReady: (() -> Unit)? = null
    override var onTerminalDisconnected: (() -> Unit)? = null
    override var onSessionDiscard: (() -> Unit)? = null
    override var onTitleChanged: ((String) -> Unit)? = null
    override var onKeyProcessed: (() -> Unit)? = null
    override var onShortcutDetected: ((KeyEvent) -> Unit)? = null

    init {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true

        layoutParams =
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )

        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                Log.d("ConsoleView", "Enter key intercepted in Kotlin")
                try {
                    outputStream?.write("\n".toByteArray())
                    outputStream?.flush()
                    return@setOnKeyListener true
                } catch (e: IOException) {
                    Log.e("ConsoleView", "Failed to write to console", e)
                }
            }
            false
        }

        addJavascriptInterface(
            object {
                @JavascriptInterface
                fun sendInput(data: String) {
                    val hex = data.toByteArray().joinToString(" ") { "%02x".format(it) }
                    Log.d("ConsoleView", "Write to VM: $hex")
                    try {
                        outputStream?.write(data.toByteArray())
                        outputStream?.flush()
                    } catch (e: IOException) {
                        Log.e("ConsoleView", "Failed to write to console", e)
                    }
                }

                @JavascriptInterface
                fun onTerminalReady() {
                    Log.d("ConsoleView", "Terminal ready")
                    onTerminalReady?.invoke()
                }

                @JavascriptInterface
                fun onKeyProcessed() {
                    post { onKeyProcessed?.invoke() }
                }
            },
            "ConsoleApp",
        )

        loadUrl("file:///android_asset/console.html")
    }

    fun startPiping(input: InputStream, output: OutputStream, vmName: String = "vm") {
        this.inputStream = input
        this.outputStream = output

        readThread =
            thread(start = true, name = "ConsoleReadThread") {
                val buffer = ByteArray(1024)
                val lineBuffer = java.io.ByteArrayOutputStream()
                try {
                    while (!Thread.interrupted()) {
                        val n = inputStream?.read(buffer) ?: -1
                        if (n == -1) {
                            post { onTerminalDisconnected?.invoke() }
                            break
                        }
                        if (n > 0) {
                            val base64Data = Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP)
                            post {
                                evaluateJavascript(
                                    "if (window.onConsoleData) { window.onConsoleData('$base64Data'); }",
                                    null,
                                )
                            }

                            for (i in 0 until n) {
                                val b = buffer[i]
                                lineBuffer.write(b.toInt())
                                if (b == '\n'.code.toByte()) {
                                    val lineBytes = lineBuffer.toByteArray()
                                    val line = String(lineBytes, Charsets.UTF_8).trimEnd('\r', '\n')
                                    if (line.isNotEmpty()) {
                                        Log.d("${vmName}-console", line)
                                    }
                                    lineBuffer.reset()
                                }
                            }
                        }
                    }
                } catch (e: IOException) {
                    if (e !is java.io.InterruptedIOException) {
                        Log.e("ConsoleView", "Error reading from console", e)
                    }
                }
            }
    }

    fun stopPiping() {
        readThread?.interrupt()
        readThread = null
        inputStream = null
        outputStream = null
    }
}

class TtyCView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TermuxView(context, attrs), TtyView {
    override var onTerminalReady: (() -> Unit)? = null
    override var onTerminalDisconnected: (() -> Unit)? = null
    override var onSessionDiscard: (() -> Unit)? = null
    override var onTitleChanged: ((String) -> Unit)? = null
    override var onKeyProcessed: (() -> Unit)? = null // New
    override var onShortcutDetected: ((KeyEvent) -> Unit)? = null // New

    private var fontSizeInit: Float = context.resources.configuration.fontScale * DEFAULT_FONT_SIZE
    private var fontSizeNow: Int = fontSizeInit.toInt()
    private var theme: TerminalTheme? = null
    private var backColor: Int = android.graphics.Color.BLACK

    public var isCtrlDown: Int = MODKEY_UP
    public var isShiftDown: Int = MODKEY_UP
    public var isAltDown: Int = MODKEY_UP

    var hasPhysicalKeyboard: Boolean = false

    init {
        layoutParams =
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            )
        updateViewFontSize(fontSizeInit.toInt())
        setDefaultFocusHighlightEnabled(false)
        setFocusableInTouchMode(true)
        setBackgroundColor(backColor)
    }

    private fun updateViewFontSize(size: Int) {
        setTextSize(size) // initial font size, no scaling
        fontSizeNow = size
    }

    override fun showSoftInput() {
        if (requestFocus()) {
            if (!hasPhysicalKeyboard) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(this, 0)
            }
        }
    }

    override fun hideSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun disableCtrlKey() { isCtrlDown = MODKEY_UP }
    override fun enableCtrlKey() { isCtrlDown = MODKEY_DOWN }
    override fun disableShiftKey() { isShiftDown = MODKEY_UP }
    override fun enableShiftKey() { isShiftDown = MODKEY_DOWN }
    override fun disableAltKey() { isAltDown = MODKEY_UP }
    override fun enableAltKey() { isAltDown = MODKEY_DOWN }
    override fun mapCtrlKey() {}
    override fun onResume() {}
    override fun onPause() {}

    fun setTheme(theme: TerminalTheme) {
        if (theme.isInvalid) return

        this.theme = theme
        val themeProps = Properties().apply {
            theme.foreground    ?.let { setProperty("foreground", it) }
            theme.background    ?.let { setProperty("background", it) }
            theme.cursor        ?.let { setProperty("cursor",     it) }
            theme.black         ?.let { setProperty("color0",     it) }
            theme.red           ?.let { setProperty("color1",     it) }
            theme.green         ?.let { setProperty("color2",     it) }
            theme.yellow        ?.let { setProperty("color3",     it) }
            theme.blue          ?.let { setProperty("color4",     it) }
            theme.magenta       ?.let { setProperty("color5",     it) }
            theme.cyan          ?.let { setProperty("color6",     it) }
            theme.white         ?.let { setProperty("color7",     it) }
            theme.brightBlack   ?.let { setProperty("color8" ,    it) }
            theme.brightRed     ?.let { setProperty("color9" ,    it) }
            theme.brightGreen   ?.let { setProperty("color10",    it) }
            theme.brightYellow  ?.let { setProperty("color11",    it) }
            theme.brightBlue    ?.let { setProperty("color12",    it) }
            theme.brightMagenta ?.let { setProperty("color13",    it) }
            theme.brightCyan    ?.let { setProperty("color14",    it) }
            theme.brightWhite   ?.let { setProperty("color15",    it) }
            // The following fields are ignored:
            // val name: String,
            // val selectionBackground: String? = null,
            // val selectionForeground: String? = null,
            // val cursorAccent: String? = null,
            // val isPreset: Boolean = false,
            // val isInvalid: Boolean = false,
        }
        try {
            TerminalColors.COLOR_SCHEME.updateWith(
                Properties().apply { putAll(themeProps) }
            )
            mEmulator?.reset()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Failed to set terminal theme", e)
            TerminalColors.COLOR_SCHEME.updateWith(Properties())
        }
        backColor = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND]!!
        setBackgroundColor(backColor)
    }

    fun asSessionClient(): ConsoleSessionClient {
        return ConsoleSessionClient()
    }

    fun asViewClient(): ConsoleViewClient {
        return ConsoleViewClient()
    }

    override fun attachSession(session: TerminalSession): Boolean {
        val result = super.attachSession(session)
        onTerminalReady?.invoke()
        return result
    }

    companion object {
        const val TAG: String = "TtyCView"
        private const val DEFAULT_FONT_SIZE = 30
        private const val MODKEY_UP = 0
        private const val MODKEY_DOWN = 1
    }

    // Console session interface
    inner class ConsoleSessionClient(): TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            onScreenUpdated()
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            (this@TtyCView).onTitleChanged?.invoke(changedSession.getTitle() ?: "")
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {}

        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            if (text == null) return
            val clipboard = getContext()?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) return
            val clip: ClipData = ClipData.newPlainText("Termux copy text", text)
            clipboard.setPrimaryClip(clip)
        }

        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            (getContext()?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                ?.primaryClip
                ?.getItemAt(0)
                ?.let {
                    val text = it.coerceToText(getContext())
                    if (!text.isEmpty()) mEmulator?.paste(text.toString());
                }
        }

        override fun onBell(session: TerminalSession) {}

        override fun onColorsChanged(session: TerminalSession) {
            val terminalBackColor = mEmulator?.backColor
            if (terminalBackColor != null && terminalBackColor != backColor) {
                backColor = terminalBackColor
                setBackgroundColor(backColor)
            }
        }

        override fun onTerminalCursorStateChange(state: Boolean) {}

        override fun onResizeTtyWindow(columns: Int, rows: Int) {
            VmController.resizeTtyWindow(columns, rows)
        }

        override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}



        override fun getTerminalCursorStyle(): Int = TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE



        override fun logError(tag: String, message: String) { Log.e(TAG, message) }

        override fun logWarn(tag: String, message: String) { Log.w(TAG, message) }

        override fun logInfo(tag: String, message: String) { Log.i(TAG, message) }

        override fun logDebug(tag: String, message: String) { Log.d(TAG, message) }

        override fun logVerbose(tag: String, message: String) { Log.v(TAG, message) }

        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(TAG, message, e) }

        override fun logStackTrace(tag: String, e: Exception) { Log.e(TAG, "$e", e) }
    }

    // Console terminal view interface
    inner class ConsoleViewClient(): TerminalViewClient {

        /**
         * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
         */
        override fun onScale(scale: Float): Float {
            val fontSizeNext = (fontSizeInit * scale).toInt()
            if (fontSizeNow != fontSizeNext) {
                updateViewFontSize(fontSizeNext)
            }
            return scale
        }

        /**
         * On a single tap on the terminal if terminal mouse reporting not enabled.
         */
        override fun onSingleTapUp(e: MotionEvent) {
            // Let the compose code handles the inconsistency
            showSoftInput()
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean { return true }

        override fun shouldEnforceCharBasedInput(): Boolean { return false } // TODO: make configurable

        override fun shouldUseCtrlSpaceWorkaround(): Boolean { return false } // TODO: make configurable

        override fun isTerminalViewSelected(): Boolean {
            // FIXME: what to do here?
            return isFocused()
        }

        override fun copyModeChanged(copyMode: Boolean) {} // on finish selecting text or deselecting

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
            if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT) {
                isCtrlDown = MODKEY_DOWN
            }
            if (keyCode == KeyEvent.KEYCODE_ALT_LEFT) {
                isAltDown = MODKEY_DOWN
            }
            if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT) {
                isShiftDown = MODKEY_DOWN
            }
            return false
        }

        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
            // This is called with hardware key presses and occasionally software (e.g. AOSP keyboard Enter and Backspace)
            if (KeyEvent.isModifierKey(keyCode)) {
                if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT) {
                    isCtrlDown = MODKEY_UP
                }
                if (keyCode == KeyEvent.KEYCODE_ALT_LEFT) {
                    isAltDown = MODKEY_UP
                }
                if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT) {
                    isShiftDown = MODKEY_UP
                }
            } else {
                // This cannot be put into onKeyDown because read*Key() is called after that.
                onNonModifierKey()
            }
            return false
        }

        override fun onLongPress(event: MotionEvent): Boolean {
            // No special handling
            return false
        }

        override fun readControlKey(): Boolean { return isCtrlDown != MODKEY_UP }

        override fun readAltKey(): Boolean { return isAltDown != MODKEY_UP }

        override fun readShiftKey(): Boolean { return isShiftDown != MODKEY_UP }

        // TODO: keys absent from virtual modifier keyboard

        override fun readFnKey(): Boolean { return false }

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
            // This is called after read*Key() are called and logic processed.
            onNonModifierKey()
            return false
        }

        fun onNonModifierKey() {
            // Clear button holding.
            onKeyProcessed?.invoke()
        }

        override fun onEmulatorSet() {}

        override fun logError(tag: String, message: String) { Log.e(TAG, message) }

        override fun logWarn(tag: String, message: String) { Log.w(TAG, message) }

        override fun logInfo(tag: String, message: String) { Log.i(TAG, message) }

        override fun logDebug(tag: String, message: String) { Log.d(TAG, message) }

        override fun logVerbose(tag: String, message: String) { Log.v(TAG, message) }

        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(TAG, message, e) }

        override fun logStackTrace(tag: String, e: Exception) { Log.e(TAG, "$e", e) }
    }
}

