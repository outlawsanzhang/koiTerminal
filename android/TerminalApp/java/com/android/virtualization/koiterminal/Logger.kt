/*
 * Copyright (C) 2024 The Android Open Source Project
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
package com.android.virtualization.koiterminal

import android.content.Context
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineConfig
import android.system.virtualmachine.VirtualMachineException
import android.util.Log
import androidx.annotation.WorkerThread
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class ConsoleIOManager(
    vm: VirtualMachine,
    private val executor: ExecutorService,
    private val tag: String
) {
    private val consoleOutReadingStream = vm.getConsoleOutput()
    var isConsoleInReady = true
        private set
    private val consoleInWritingStream = try { vm.getConsoleInput() } catch (e: VirtualMachineException) { isConsoleInReady = false; null }
    private var terminalSession: TerminalSession? = null
    private val vmName = vm.name
    internal var stopPipingTask: CompletableFuture<Void>? = null
        private set

    fun getOrCreateTerminalSession(client: TerminalSessionClient): TerminalSession {
        stopPipingTask = CompletableFuture<Void>()
        if (terminalSession == null) {
            terminalSession = TerminalSession(consoleOutReadingStream, consoleInWritingStream, 10240, client) // FIXME: hard-coded number of buffer lines
        } else {
            terminalSession!!.updateTerminalSessionClient(client)
        }
        return terminalSession!!
    }

    fun stopPiping() {
        terminalSession?.disconnectTerminal(true)
        stopPipingTask?.complete(null)
    }
}

internal object NoLogger {
    private val TAG = "NoLogger"
    private val OOM_PATTERNS =
        listOf("Out of memory", "oom-kill", "Kernel panic - not syncing: Out of memory")

    private var oomDetectedInCurrentSession = false
    private val _oomEvents =
        Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val oomEvents = _oomEvents.receiveAsFlow()
    var consoleIO: ConsoleIOManager? = null
        private set
    private var executor: ExecutorService? = null

    fun setup(
        context: Context,
        vm: VirtualMachine,
        executor: ExecutorService,
        skipConsole: Boolean = false,
    ): ConsoleIOManager {
        val tag = vm.name
        oomDetectedInCurrentSession = false

        this.executor = executor
        consoleIO = ConsoleIOManager(vm, executor, tag)
        return consoleIO!!
    }

    fun isOomDetected(context: Context, vmName: String): Boolean {
        if (oomDetectedInCurrentSession) {
            return true
        }
        return false
    }

    // Suspend cooperatively for up to 200ms waiting for remaining console logs to flush.
    // This yields the event loop rather than blocking OS threads during VM shutdown callbacks.
    suspend fun waitForPipingToFinish() { // now also tears down consoleIO
        executor?.execute {
            consoleIO?.stopPiping()
        }
        try {
            consoleIO?.stopPipingTask?.let { withTimeoutOrNull(200) { it.await() } }
        } catch (e: Exception) {
            Log.w(TAG, "Timed out waiting for console logging to finish", e)
        }
        consoleIO = null
    }

    private suspend fun <T> CompletableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        whenComplete { result, exception ->
            if (exception == null) {
                cont.resume(result)
            } else {
                cont.resumeWithException(exception)
            }
        }
        cont.invokeOnCancellation { cancel(true) }
    }
}
