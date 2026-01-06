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
package com.android.virtualization.koiterminal

import android.content.Context
import android.os.ProfilingManager
import android.os.ProfilingResult
import android.os.ProfilingTrigger
import android.util.Log
import com.google.gson.Gson
import java.io.File
import java.util.concurrent.Executors

/** Manages ProfilingManager integration for memory anomaly and OOM detection. */
object TerminalProfilingManager {
    private const val TAG = "TerminalProfiling"
    private const val MAX_PROFILES_TO_KEEP = 3
    private val gson = Gson()

    fun initialize(context: Context) {
        val profilingManager = context.getSystemService(ProfilingManager::class.java) ?: return

        val backgroundExecutor = Executors.newSingleThreadExecutor()

        // Clean up any stale profiles from previous runs to save space on a background thread
        backgroundExecutor.execute { deleteOldProfiles(context) }

        // Register global listener for profiling results
        profilingManager.registerForAllProfilingResults(backgroundExecutor) { result ->
            val filePath = result.resultFilePath
            if (result.errorCode == ProfilingResult.ERROR_NONE && filePath != null) {
                Log.i(
                    TAG,
                    "Profiling result received: $filePath for trigger: ${result.triggerType}",
                )
                if (Application.betterBugEnabled) {
                    // BetterBug is enabled (internal/debug build).
                    // Keep the file silently. BetterBugLauncher will attach it when user files a
                    // bug.
                    Log.i(TAG, "BetterBug is enabled. Keeping profile file for future attachment.")
                } else {
                    // BetterBug is disabled (user/production build).
                    // Send telemetry and delete the large file immediately to save user's storage.
                    sendTelemetry(context, result)
                    deleteFile(filePath)
                }
            } else {
                Log.e(TAG, "Profiling failed: ${result.errorMessage} (code: ${result.errorCode})")
            }
        }

        // Register triggers for Anomaly and OOM
        val triggers = ArrayList<ProfilingTrigger>()
        try {
            triggers.add(ProfilingTrigger.Builder(ProfilingTrigger.TRIGGER_TYPE_ANOMALY).build())
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Anomaly trigger is not supported/enabled on this device", e)
        }
        try {
            triggers.add(ProfilingTrigger.Builder(ProfilingTrigger.TRIGGER_TYPE_OOM).build())
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "OOM trigger is not supported/enabled on this device", e)
        }
        if (triggers.isNotEmpty()) {
            profilingManager.addProfilingTriggers(triggers)
        }
        Log.i(TAG, "ProfilingManager triggers registered successfully.")
    }

    private fun sendTelemetry(context: Context, result: ProfilingResult) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val telemetryData =
            mapOf(
                "trigger_type" to result.triggerType,
                "success" to (result.errorCode == ProfilingResult.ERROR_NONE),
                "error_code" to result.errorCode,
                "system_low_mem" to memInfo.lowMemory,
                "avail_mem_bytes" to memInfo.availMem,
                "total_mem_bytes" to memInfo.totalMem,
            )

        // Log structured JSON warning so it is collected in bug reports (e.g. BetterBug/Buganizer)
        // TODO: Integrate with StatsD by defining a custom atom (e.g. StatsLog.write)
        // in the platform.
        val jsonPayload = gson.toJson(telemetryData)
        Log.w(TAG, "Profiling Telemetry: $jsonPayload")
    }

    private fun deleteFile(filePath: String) {
        try {
            val file = File(filePath)
            if (file.exists() && file.delete()) {
                Log.i(TAG, "Successfully deleted local profiling file: $filePath")
            } else {
                Log.w(TAG, "Failed to delete file or file does not exist: $filePath")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting profiling file: $filePath", e)
        }
    }

    private fun deleteOldProfiles(context: Context) {
        try {
            val profilingDir = File(context.filesDir, "profiling")
            if (!profilingDir.exists() || !profilingDir.isDirectory) {
                return
            }
            val files = profilingDir.listFiles { it.isFile() } ?: return
            if (files.size <= MAX_PROFILES_TO_KEEP) {
                return
            }

            // Sort by modified time descending and delete older ones
            val sortedFiles = files.sortedByDescending { it.lastModified() }
            for (i in MAX_PROFILES_TO_KEEP until sortedFiles.size) {
                val file = sortedFiles[i]
                if (file.delete()) {
                    Log.i(TAG, "Deleted old profiling dump: ${file.absolutePath}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning up old profiles", e)
        }
    }
}
