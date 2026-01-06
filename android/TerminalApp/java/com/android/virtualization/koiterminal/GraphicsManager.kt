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
package com.android.virtualization.koiterminal

import android.content.Context
import android.content.SharedPreferences

class GraphicsManager
private constructor(context: Context, private val sharedPref: SharedPreferences) {
    val isGfxstreamSupported = context.resources.getBoolean(R.bool.gfxstream_supported)
    // On some devices, Weston's default GL renderer crashes; such devices set
    // this via RRO to force the software (pixman) renderer. Independent of gfxstream support so
    // that other gfxstream devices keep their working GL renderer.
    val isWestonForcePixman = context.resources.getBoolean(R.bool.weston_force_pixman)
    val availableAccelerationTypes = run {
        if (isGfxstreamSupported) {
            GraphicsManager.AccelerationType.entries.toList()
        } else {
            GraphicsManager.AccelerationType.entries.filter {
                it != GraphicsManager.AccelerationType.Gfxstream
            }
        }
    }

    private val lock = Any()

    enum class AccelerationType(val descriptionId: Int) {
        Lavapipe(R.string.settings_graphics_renderer_software),
        Gfxstream(R.string.settings_graphics_renderer_gpu),
    }

    var accelerationType: AccelerationType
        get() =
            synchronized(lock) {
                val typeName = sharedPref.getString(ACCELERATION_TYPE_KEY, null)
                val defaultOption =
                    if (isGfxstreamSupported) AccelerationType.Gfxstream
                    else AccelerationType.Lavapipe
                return try {
                    if (typeName != null) AccelerationType.valueOf(typeName) else defaultOption
                } catch (e: IllegalArgumentException) {
                    defaultOption
                }
            }
        set(value) =
            synchronized(lock) {
                sharedPref.edit().putString(ACCELERATION_TYPE_KEY, value.name).apply()
                // TODO(b/539486562): Remove auto-disable when 2D+cross-domain support is fixed.
                if (!isGfxstreamEnabled()) {
                    sharedPref.edit().putBoolean(WAYLAND_BRIDGE_KEY, false).apply()
                }
            }

    var isWaylandBridgeEnabled: Boolean
        get() =
            synchronized(lock) {
                // TODO(b/539486562): Remove restriction when 2D+cross-domain support is fixed.
                if (!isGfxstreamEnabled()) {
                    return false
                }
                return sharedPref.getBoolean(WAYLAND_BRIDGE_KEY, false)
            }
        set(value) =
            synchronized(lock) { sharedPref.edit().putBoolean(WAYLAND_BRIDGE_KEY, value).apply() }

    fun isGfxstreamEnabled(): Boolean {
        if (
            android.os.Build.isDebuggable() &&
                java.nio.file.Files.exists(
                    ImageArchive.getSdcardPathForTesting().resolve("gfxstream")
                )
        ) {
            return true
        }
        return accelerationType == AccelerationType.Gfxstream
    }

    companion object {
        private const val PREFS_NAME = ".GRAPHICS"
        private const val ACCELERATION_TYPE_KEY = "acceleration_type"
        private const val WAYLAND_BRIDGE_KEY = "wayland_bridge"

        @Volatile private var instance: GraphicsManager? = null

        @Synchronized
        fun getInstance(context: Context): GraphicsManager {
            // Use double-checked locking for thread safety.
            return instance
                ?: synchronized(this) {
                    instance
                        ?: run {
                            val sharedPref =
                                context.getSharedPreferences(
                                    context.packageName + PREFS_NAME,
                                    Context.MODE_PRIVATE,
                                )
                            GraphicsManager(context, sharedPref).also { instance = it }
                        }
                }
        }
    }
}
