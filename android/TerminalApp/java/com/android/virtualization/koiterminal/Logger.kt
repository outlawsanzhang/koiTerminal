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
import android.util.Log
import androidx.annotation.WorkerThread
import java.io.BufferedOutputStream
import java.io.BufferedReader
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Forwards VM's console output to a file on the Android side, and VM's log output to Android logd.
 */
internal object Logger {
    private val TAG = "Logger"
    private val OOM_PATTERNS =
        listOf("Out of memory", "oom-kill", "Kernel panic - not syncing: Out of memory")

    private var oomDetectedInCurrentSession = false
    private val _oomEvents =
        Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val oomEvents = _oomEvents.receiveAsFlow()

    private var consoleLoggingTask: CompletableFuture<Void>? = null

    fun setup(
        context: Context,
        vm: VirtualMachine,
        executor: ExecutorService,
        skipConsole: Boolean = false,
    ) {
        val tag = vm.name
        val dir = context.getFileStreamPath(vm.name + ".log").toPath()

        oomDetectedInCurrentSession = false
        consoleLoggingTask = CompletableFuture<Void>()

        if (vm.config.debugLevel != VirtualMachineConfig.DEBUG_LEVEL_FULL) {
            Log.i(tag, "Logs are not captured. Non-debuggable VM.")
            return
        }

        if (Files.isRegularFile(dir)) {
            Log.i(tag, "Removed legacy log file: $dir")
            Files.delete(dir)
        }
        Files.createDirectories(dir)
        deleteOldLogs(dir, 10)
        val logPath = dir.resolve(LocalDateTime.now().toString() + ".txt")
        if (!skipConsole) {
            val console = vm.getConsoleOutput()
            executor.execute({
                try {
                    console.use { input ->
                        val reader = input.bufferedReader()
                        Files.newOutputStream(logPath, StandardOpenOption.CREATE).use { output ->
                            reader.forEachLine { line ->
                                if (OOM_PATTERNS.any { line.contains(it, ignoreCase = true) }) {
                                    Log.i(tag, "OOM detected in console: $line")
                                    oomDetectedInCurrentSession = true
                                    _oomEvents.trySend(Unit)
                                }
                                output.write((line + "\n").toByteArray())
                                output.flush()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to log console output. VM may be shutting down", e)
                } finally {
                    consoleLoggingTask?.complete(null)
                }
            })
        } else {
            consoleLoggingTask?.complete(null)
        }

        val log = vm.getLogOutput()
        executor.execute({
            log.use {
                try {
                    writeToLogd(it, tag)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to log VM log output. VM may be shutting down", e)
                }
            }
        })
    }

    // Called by ErrorActivity in another process.
    @WorkerThread
    public fun zipLogs(context: Context, logZipFilePath: Path) {
        Files.newOutputStream(logZipFilePath, StandardOpenOption.CREATE).use { fos ->
            ZipOutputStream(fos).use { zos ->
                val logDirs =
                    context.filesDir.listFiles { it.isDirectory() && it.name.endsWith(".log") }
                if (logDirs != null) {
                    for (dir in logDirs) {
                        val logFiles =
                            dir.listFiles { it.isFile() && it.name.endsWith(".txt") } ?: continue
                        for (file in logFiles) {
                            zipFileEntry(zos, file, context.filesDir)
                        }
                    }
                }

                // Attach profiling heap dumps if they exist
                val profilingDir = java.io.File(context.filesDir, "profiling")
                if (profilingDir.exists() && profilingDir.isDirectory) {
                    val profilingFiles = profilingDir.listFiles { it.isFile() }
                    if (profilingFiles != null) {
                        for (file in profilingFiles) {
                            zipFileEntry(zos, file, context.filesDir)
                        }
                    }
                }
            }
        }
    }

    private fun zipFileEntry(zos: ZipOutputStream, file: java.io.File, baseDir: java.io.File) {
        // To prevent absolute paths in the zip
        val entryName = file.toRelativeString(baseDir)
        zos.putNextEntry(ZipEntry(entryName))
        Files.copy(file.toPath(), zos)
        zos.closeEntry()
    }

    fun deleteOldLogs(dir: Path, numLogsToKeep: Long) {
        Files.list(dir)
            .filter { Files.isRegularFile(it) }
            .sorted(
                Comparator.comparingLong { f: Path ->
                        // for some reason, type inference didn't work here!
                        Files.getLastModifiedTime(f).toMillis()
                    }
                    .reversed()
            )
            .skip(numLogsToKeep)
            .forEach {
                try {
                    Files.delete(it)
                } catch (e: IOException) {
                    // don't bother
                }
            }
    }

    fun isOomDetected(context: Context, vmName: String): Boolean {
        if (oomDetectedInCurrentSession) {
            return true
        }
        val dir = context.getFileStreamPath("$vmName.log").toPath()
        if (!Files.isDirectory(dir)) {
            return false
        }
        val latestLog =
            try {
                Files.list(dir)
                    .filter { Files.isRegularFile(it) }
                    .max(
                        Comparator.comparingLong { f: Path ->
                            Files.getLastModifiedTime(f).toMillis()
                        }
                    )
                    .orElse(null)
            } catch (e: IOException) {
                null
            } ?: return false

        try {
            Files.newBufferedReader(latestLog).use { reader ->
                return reader.lines().anyMatch { line ->
                    OOM_PATTERNS.any { line.contains(it, ignoreCase = true) }
                }
            }
        } catch (e: IOException) {
            Log.w(vmName, "Failed to read log file for OOM detection", e)
            return false
        }
    }

    // Suspend cooperatively for up to 200ms waiting for remaining console logs to flush.
    // This yields the event loop rather than blocking OS threads during VM shutdown callbacks.
    suspend fun waitForLoggingToFinish() {
        try {
            consoleLoggingTask?.let { withTimeoutOrNull(200) { it.await() } }
        } catch (e: Exception) {
            Log.w(TAG, "Timed out waiting for console logging to finish", e)
        }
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

    @Throws(IOException::class)
    private fun writeToLogd(input: InputStream?, tag: String?) {
        val reader = BufferedReader(InputStreamReader(input))
        reader
            .useLines { lines -> lines.takeWhile { !Thread.interrupted() } }
            .forEach { Log.d(tag, it) }
    }

    private class LineBufferedOutputStream(out: OutputStream?) : BufferedOutputStream(out) {
        @Throws(IOException::class)
        override fun write(buf: ByteArray, off: Int, len: Int) {
            super.write(buf, off, len)
            (0 until len).firstOrNull { buf[off + it] == '\n'.code.toByte() }?.let { flush() }
        }
    }
}
