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
import android.util.AttributeSet
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import com.android.virtualization.koiterminal.TerminalView
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

class ConsoleView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TerminalView(context, attrs) {

    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var readThread: Thread? = null

    var onTerminalReady: (() -> Unit)? = null
    var onTerminalDisconnected: (() -> Unit)? = null
    var onTitleChanged: ((String) -> Unit)? = null
    override var onKeyProcessed: (() -> Unit)? = null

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
