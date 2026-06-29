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

import android.crosvm.ICrosvmAndroidDisplayService
import android.graphics.PixelFormat
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ServiceManager
// import android.system.virtualizationservice_internal.IVirtualizationServiceInternal // This is privileged API
import android.util.Log
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManagerPolicyConstants.APPLICATION_MEDIA_OVERLAY_SUBLAYER
import com.android.virtualization.koiterminal.Constants.TAG
import com.android.virtualization.koiterminal.DisplayProvider.CursorHandler
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.koiterminal.new2.ui.main.DisplayResolution
import java.io.IOException
import java.lang.Exception
import java.lang.RuntimeException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import libcore.io.IoBridge

/** Provides Android-side surface from given SurfaceView to a VM instance as a display for that */
internal class DisplayProvider(
    private val mainView: SurfaceView,
    private val cursorView: SurfaceView,
    private val width: Int,
    private val height: Int,
    initialResolution: DisplayResolution,
    private val cid: Int,
) {
    private var cursorHandler: CursorHandler? = null
    private val displayService: ICrosvmAndroidDisplayService by lazy {
        val b = ServiceManager.waitForService("android.system.virtualizationservice")
        // val virtService = IVirtualizationServiceInternal.Stub.asInterface(b)
        // val b2 = virtService.waitDisplayService(cid)
        // ICrosvmAndroidDisplayService.Stub.asInterface(b2)
        Log.w(TAG, "Service android.system.virtualizationservice is $b")
        ICrosvmAndroidDisplayService.Stub.asInterface(b) // will crash anyway
    }

    private var currentResolution = initialResolution

    init {
        mainView.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        mainView.holder.addCallback(Callback(SurfaceKind.MAIN))
        cursorView.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        cursorView.holder.addCallback(Callback(SurfaceKind.CURSOR))
        cursorView.holder.setFormat(PixelFormat.RGBA_8888)
        cursorView.setCompositionOrder(APPLICATION_MEDIA_OVERLAY_SUBLAYER)
    }

    fun setResolution(resolution: DisplayResolution) {
        if (currentResolution != resolution) {
            currentResolution = resolution
            mainView.post {
                if (mainView.holder.surface.isValid) {
                    updateDisplayResolution(mainView.holder, resolution)
                }
            }
        }
    }

    enum class SurfaceKind {
        MAIN,
        CURSOR,
    }

    inner class Callback(private val surfaceKind: SurfaceKind) : SurfaceHolder.Callback {
        fun isForCursor(): Boolean {
            return surfaceKind == SurfaceKind.CURSOR
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            if (surfaceKind == SurfaceKind.MAIN) {
                holder.setFixedSize(width, height)
                updateDisplayResolution(holder, currentResolution)
            }
            try {
                displayService.setSurface(holder.surface, isForCursor())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to present surface $surfaceKind to VM", e)
            }
            try {
                if (surfaceKind == SurfaceKind.CURSOR) {
                    val stream = createNewCursorStream()
                    displayService.setCursorStream(stream)
                }
            } catch (e: Exception) {
                // TODO: don't consume exceptions here too
                Log.e(TAG, "Failed to configure surface $surfaceKind", e)
            }
            if (surfaceKind == SurfaceKind.MAIN) {
                syncCursorReparenting()
                if (mainView is DisplaySurfaceView) {
                    mainView.refreshDisplay()
                }
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            try {
                if (surfaceKind == SurfaceKind.MAIN) {
                    updateDisplayResolution(holder, currentResolution)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to resize display", e)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (surfaceKind == SurfaceKind.CURSOR) {
                cursorHandler?.stopHandler()
                cursorHandler = null
            }
            try {
                displayService.removeSurface(isForCursor())
            } catch (e: DeadObjectException) {
                Log.w(TAG, "The display service is already dead", e)
            } catch (e: RemoteException) {
                throw RuntimeException("Error while destroying surface for $surfaceKind", e)
            }
        }
    }

    private fun syncCursorReparenting() {
        val cursor = cursorView.surfaceControl
        val main = mainView.surfaceControl
        if (cursor.isValid && main.isValid) {
            SurfaceControl.Transaction().reparent(cursor, main).apply()
        }
    }

    private fun updateDisplayResolution(holder: SurfaceHolder, resolution: DisplayResolution) {
        val width = mainView.width
        val height = mainView.height
        if (width == 0 || height == 0) {
            return
        }

        val scale = resolution.scale

        val scaledWidth = (width * scale).toInt()
        val scaledHeight = (height * scale).toInt()

        val dpi = (mainView.resources.configuration.densityDpi * scale).toInt()
        val refreshRate = 60
        VmController.resizeDisplay(scaledWidth, scaledHeight, dpi, refreshRate)
        holder.setFixedSize(scaledWidth, scaledHeight)
    }

    private fun createNewCursorStream(): ParcelFileDescriptor? {
        cursorHandler?.stopHandler()
        var pfds: Array<ParcelFileDescriptor> =
            try {
                ParcelFileDescriptor.createSocketPair()
            } catch (e: IOException) {
                throw RuntimeException("Failed to create socketpair for cursor stream", e)
            }
        cursorHandler = CursorHandler(pfds[0]).also { it.start() }
        return pfds[1]
    }

    /**
     * Thread reading cursor coordinate from a stream, and updating the position of the cursor
     * surface accordingly.
     */
    private inner class CursorHandler(private val stream: ParcelFileDescriptor) :
        Thread("CursorHandler") {
        private val transaction: SurfaceControl.Transaction = SurfaceControl.Transaction()

        init {
            if (cursorView.surfaceControl.isValid && mainView.surfaceControl.isValid) {
                transaction.reparent(cursorView.surfaceControl, mainView.surfaceControl).apply()
            }
        }

        /**
         * Terminate the coordinate reader thread immediately. We invoke both [interrupt] and
         * [stream.close]: [interrupt] exits Java-space execution, while [stream.close] closes the
         * underlying file descriptor to force an immediate EOF/IOException out of native
         * [IoBridge.read], which otherwise completely ignores Java thread interruptions.
         */
        fun stopHandler() {
            interrupt()
            try {
                stream.close()
            } catch (e: IOException) {
                Log.w(TAG, "Failed to close cursor stream on stop: ${e.javaClass.simpleName}")
            }
        }

        override fun run() {
            try {
                val byteBuffer = ByteBuffer.allocate(8 /* (x: u32, y: u32) */)
                byteBuffer.order(ByteOrder.LITTLE_ENDIAN)
                while (true) {
                    if (interrupted()) {
                        Log.d(TAG, "CursorHandler thread interrupted!")
                        return
                    }
                    byteBuffer.clear()
                    val bytes =
                        IoBridge.read(
                            stream.fileDescriptor,
                            byteBuffer.array(),
                            0,
                            byteBuffer.array().size,
                        )
                    if (bytes == -1) {
                        Log.e(TAG, "cannot read from cursor stream, stop the handler")
                        return
                    }
                    val x = (byteBuffer.getInt() and -0x1).toFloat()
                    val y = (byteBuffer.getInt() and -0x1).toFloat()
                    if (!cursorView.surfaceControl.isValid) {
                        Log.d(TAG, "SurfaceControl for cursor is released.")
                        return
                    }
                    transaction.setPosition(cursorView.surfaceControl, x, y).apply()
                }
            } catch (e: IOException) {
                if (interrupted() || !stream.fileDescriptor.valid()) {
                    Log.d(
                        TAG,
                        "CursorHandler terminated gracefully via stream closure or interrupt.",
                    )
                } else {
                    Log.e(TAG, "Failed to run CursorHandler", e)
                }
            } finally {
                try {
                    stream.close()
                } catch (e: IOException) {
                    Log.w(TAG, "Error closing stream in CursorHandler finally", e)
                }
                try {
                    transaction.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing surface transaction in CursorHandler finally", e)
                }
            }
        }
    }
}
