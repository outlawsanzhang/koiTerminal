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

package com.android.virtualization.koiterminal

import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.viewinterop.AndroidView

class WaylandActivity : ComponentActivity() {
    companion object {
        const val EXTRA_WAYLAND_ACTIVITY_ID = "dev.crosvm.waylandbridge.ACTIVITY_ID"
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // TODO(b/502724009): Set task description/title based on the Wayland app name.
        val activityId = intent.getLongExtra(EXTRA_WAYLAND_ACTIVITY_ID, -1)

        // We do not want Android to launch this for us, at least for now we want to keep it simple
        // though I don't know if this is enough to distinguish launch from us vs system
        if (activityId == -1L) {
            finish()
            return
        }

        // self register to Application
        val appContext = applicationContext as Application
        appContext.registerWaylandActivity(activityId, this)

        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                WaylandSurfaceContainer(
                    modifier =
                        Modifier.fillMaxSize()
                            .focusable()
                            .windowInsetsPadding(WindowInsets.systemBars)
                            .onKeyEvent {
                                Log.v(
                                    "WAYLAND-ANDROID-BRIDGE",
                                    "KeyEvent: ${it.nativeKeyEvent.toString()}",
                                )
                                appContext.keyEventHandler(activityId, it.nativeKeyEvent)
                                true
                            }
                            .pointerInteropFilter {
                                Log.v("WAYLAND-ANDROID-BRIDGE", "pointerInteropFilter event: ${it}")
                                appContext.motionEventHandler(activityId, it)
                                true
                            },
                    activityId = activityId,
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val activityId = intent.getLongExtra(EXTRA_WAYLAND_ACTIVITY_ID, -1)
        if (activityId != -1L) {
            Application.unregisterWaylandActivity(activityId)
            if (isFinishing) {
                val appContext = applicationContext as Application
                appContext.onWaylandActivityFinished(activityId)
            }
        }
    }

    fun shutdown() {
        finish()
    }
}

@Composable
fun WaylandSurfaceContainer(modifier: Modifier = Modifier, activityId: Long) {
    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(
                    object : SurfaceHolder.Callback2 {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            val appContext = context.applicationContext as Application
                            appContext.onWaylandSurfaceCreated(activityId, holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                            val appContext = context.applicationContext as Application
                            appContext.onWaylandSurfaceChanged(activityId, format, width, height)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            val appContext = context.applicationContext as Application
                            appContext.onWaylandSurfaceDestroyed(activityId)
                        }

                        override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
                            val appContext = context.applicationContext as Application
                            appContext.onWaylandSurfaceRedrawNeeded(activityId)
                        }
                    }
                )
            }
        },
        modifier = modifier.fillMaxSize(),
    )
}
