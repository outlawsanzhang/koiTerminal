/*
 * Copyright 2025 The Android Open Source Project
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

import android.app.ActivityOptions
import android.app.Application as AndroidApplication
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import com.android.virtualization.koiterminal.new2.core.Installer
import com.android.virtualization.koiterminal.new2.core.VmController
import java.io.File
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicLong

data class WaylandWindow(
    val activityId: Long,
    val activity: WaylandActivity,
    val surfaceState: Boolean,
)

public class Application : AndroidApplication() {
    private var initThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        initialize()
        Installer.initialize(this)
        VmController.initialize(this)
        setupNotificationChannels()
        TerminalProfilingManager.initialize(this)

        initWaylandBridge()
    }

    override fun onTerminate() {
        super.onTerminate()
        initThread?.interrupt()
        try {
            initThread?.join(1000)
        } catch (e: InterruptedException) {
            Log.w(TAG, "Interrupted during JNI thread join", e)
        }
        initThread = null
    }

    private fun initialize() {
        betterBugEnabled = BetterBugLauncher.isBetterBugEnabled(this)
    }

    private fun setupNotificationChannels() {
        val nm = getSystemService<NotificationManager>(NotificationManager::class.java)

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_LONG_RUNNING_ID,
                getString(R.string.notif_channel_long_running),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SYSTEM_EVENTS_ID,
                getString(R.string.notif_channel_system_events),
                NotificationManager.IMPORTANCE_HIGH,
            )
        )
    }

    private fun initWaylandBridge() {
        try {
            System.loadLibrary("wayland_android_bridge")
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "Failed to load wayland_android_bridge", e)
            waylandBridgeAvailable = false
            return
        }

        appObject = this
        // Use a larger stack size (4MB) to prevent StackOverflowError during Vulkan/Wayland
        // rendering operations in the JNI bridge.
        initThread =
            Thread(
                null,
                {
                    val xkbDestDir = java.io.File(filesDir, "xkb")
                    val successMarker = java.io.File(xkbDestDir, ".success_version_$XKB_VERSION")
                    if (!successMarker.exists()) {
                        Log.i(TAG, "XKB assets missing or version mismatch. Re-copying...")
                        xkbDestDir.deleteRecursively()
                        if (copyAssetFolder(this, "xkb", xkbDestDir)) {
                            try {
                                successMarker.createNewFile()
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to create XKB success marker", e)
                            }
                        } else {
                            Log.e(TAG, "Failed to copy XKB assets recursively.")
                        }
                    }
                    if (successMarker.exists()) {
                        try {
                            // TODO(b/502724009): Configure XKB_CONFIG_ROOT and XDG_RUNTIME_DIR in
                            // JNI.
                            val dm = resources.displayMetrics
                            val dpi = dm.densityDpi

                            waylandBridgeAvailable = true
                            nativeEntry(filesDir.absolutePath, dpi)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to start native JNI bridge", e)
                        }
                    } else {
                        Log.e(TAG, "Aborting native JNI bridge start: XKB asset copier failed.")
                    }
                },
                "WaylandBridgeInit",
                4 * 1024 * 1024L,
            )
        initThread?.start()
    }

    private fun copyAssetFolder(
        context: Context,
        srcFolder: String,
        destFolder: java.io.File,
    ): Boolean {
        val assets =
            try {
                context.assets.list(srcFolder)
            } catch (e: java.io.IOException) {
                null
            }
        if (assets == null || assets.isEmpty()) {
            return copyAssetFile(context, srcFolder, destFolder)
        } else {
            if (!destFolder.exists()) {
                if (!destFolder.mkdirs()) {
                    return false
                }
            }
            var success = true
            for (asset in assets) {
                if (
                    !copyAssetFolder(context, "$srcFolder/$asset", java.io.File(destFolder, asset))
                ) {
                    success = false
                }
            }
            return success
        }
    }

    private fun copyAssetFile(context: Context, srcFile: String, destFile: java.io.File): Boolean {
        try {
            context.assets.open(srcFile).use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy asset file: $srcFile to ${destFile.absolutePath}", e)
            return false
        }
    }

    private external fun nativeEntry(filesDir: String, dpi: Int)

    private external fun waylandSurfaceEventNoArg(activityId: Long, eventType: Int)

    private external fun waylandSurfaceCreated(activityId: Long, surface: android.view.Surface)

    private external fun waylandSurfaceChanged(
        activityId: Long,
        format: Int,
        width: Int,
        height: Int,
    )

    external fun keyEventHandler(activityId: Long, keyEvent: KeyEvent)

    external fun motionEventHandler(activityId: Long, motionEvent: MotionEvent)

    fun registerWaylandActivity(activityId: Long, activity: WaylandActivity) {
        allWaylandWindows[activityId] = WaylandWindow(activityId, activity, false)
    }

    fun onWaylandSurfaceCreated(activityId: Long, surface: android.view.Surface) {
        val window = allWaylandWindows[activityId]
        if (window != null) {
            allWaylandWindows[activityId] = WaylandWindow(activityId, window.activity, true)
            if (waylandBridgeAvailable) {
                waylandSurfaceCreated(activityId, surface)
            } else {
                Log.w(
                    TAG,
                    "waylandBridgeNotAvailable when surface created for activityId $activityId",
                )
            }
        } else {
            Log.w(TAG, "onWaylandSurfaceCreated: activityId $activityId not registered")
        }
    }

    fun onWaylandSurfaceChanged(activityId: Long, format: Int, width: Int, height: Int) {
        if (waylandBridgeAvailable) {
            waylandSurfaceChanged(activityId, format, width, height)
        }
    }

    fun onWaylandSurfaceDestroyed(activityId: Long) {
        if (waylandBridgeAvailable) {
            waylandSurfaceEventNoArg(activityId, 1)
        }
    }

    fun onWaylandActivityFinished(activityId: Long) {
        if (waylandBridgeAvailable) {
            waylandSurfaceEventNoArg(activityId, 3)
        }
    }

    fun onWaylandSurfaceRedrawNeeded(activityId: Long) {
        if (waylandBridgeAvailable) {
            waylandSurfaceEventNoArg(activityId, 2)
        }
    }

    companion object {
        private const val TAG = "VmTerminalApp"
        private const val XKB_VERSION = 1
        const val CHANNEL_LONG_RUNNING_ID = "long_running"
        const val CHANNEL_SYSTEM_EVENTS_ID = "system_events"

        // Primitives can't be lazyinit. Provide default.
        var betterBugEnabled: Boolean = false
            private set

        const val EXTRA_WAYLAND_ACTIVITY_ID = "dev.crosvm.waylandbridge.ACTIVITY_ID"

        lateinit var appObject: Application
        private val nextSurfaceRequestId = AtomicLong(0)
        var allWaylandWindows: ConcurrentSkipListMap<Long, WaylandWindow> = ConcurrentSkipListMap()
        var waylandBridgeAvailable = false
            private set

        @JvmStatic
        fun createWaylandActivity(widthInPixels: Int, heightInPixels: Int): Long {
            val intent = Intent(appObject, WaylandActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)

            val activityId = nextSurfaceRequestId.getAndAdd(1)
            intent.putExtra(EXTRA_WAYLAND_ACTIVITY_ID, activityId)

            val bounds = Rect(0, 0, widthInPixels, heightInPixels)
            val activityOptions = ActivityOptions.makeBasic()
            activityOptions.launchBounds = bounds

            appObject.startActivity(intent, activityOptions.toBundle())
            return activityId
        }

        @JvmStatic
        @Synchronized
        fun closeWaylandActivity(id: Long) {
            // TODO(b/330257000): Remove this after upstream clean up as it is not used.
            val window = allWaylandWindows[id]
            window?.activity?.shutdown()
            allWaylandWindows.remove(id)
        }

        @JvmStatic
        fun unregisterWaylandActivity(id: Long) {
            allWaylandWindows.remove(id)
        }

        @JvmStatic private external fun openSocketFileOPath(path: String): Int

        @JvmStatic
        fun getWaylandSocketFileOPathFd(context: Context): ParcelFileDescriptor? {
            if (!waylandBridgeAvailable) {
                return null
            }
            val socketFile = File(context.filesDir, "wayland-0")
            if (!socketFile.exists()) {
                Log.e(TAG, "Wayland socket file not found: ${socketFile.absolutePath}")
                return null
            }
            Log.i(TAG, "Opening Wayland socket file with O_PATH: ${socketFile.absolutePath}")

            val fd = openSocketFileOPath(socketFile.absolutePath)
            if (fd < 0) {
                Log.e(TAG, "Failed to open socket file with O_PATH: ${socketFile.absolutePath}")
                return null
            }
            return ParcelFileDescriptor.adoptFd(fd)
        }

        @JvmStatic
        fun sendToast(toast_text: String) {
            val mainThreadHandler = Handler(Looper.getMainLooper())
            mainThreadHandler.post {
                Toast.makeText(appObject, toast_text, Toast.LENGTH_SHORT).show()
            }
        }

        fun getInstance(c: Context): Application = c.getApplicationContext() as Application
    }
}
