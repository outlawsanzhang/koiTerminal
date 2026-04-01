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

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.VmSocketAddress
import android.system.virtualmachine.VirtualMachine
import android.system.virtualmachine.VirtualMachineException
import android.util.Log
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class AndroidToVmBridge(
    private val vm: VirtualMachine,
    private val errorCallback: (String) -> Unit,
    private val vmPort: Int = 7681,
    public val secretKey: String = UUID.randomUUID().toString(),
) {

    companion object {
        private const val TAG = "AndroidToVmBridge"
        // 600 retries * 100ms = 60 seconds total wait
        private const val MAX_RETRIES = 600
        private const val RETRY_DELAY_MS = 100L
        private const val BUFFER_SIZE = 8192
    }

    private val authCookie = "access_token=$secretKey"
    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)

    /**
     * Starts the bridge.
     *
     * @return The bound local TCP port, or null if failed.
     */
    // TODO(b/464250786): we should initiate this function when a guest agent reports its readiness
    fun start(): Int? {
        if (isRunning.get()) return serverSocket?.localPort

        return try {
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            this.serverSocket = socket
            this.isRunning.set(true)

            val port = socket.localPort
            Log.i(TAG, "Bridge started on 127.0.0.1:$port (Target VM port:$vmPort)")

            thread(name = "Bridge-Listener") { listenLoop(socket) }
            port
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start bridge", e)
            null
        }
    }

    fun stop() {
        if (isRunning.compareAndSet(true, false)) {
            try {
                serverSocket?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error while closing server socket", e)
            }
            serverSocket = null
        }
    }

    private fun listenLoop(socket: ServerSocket) {
        try {
            while (isRunning.get()) {
                val clientSocket = socket.accept()
                thread(name = "Bridge-Client") { handleClient(clientSocket) }
            }
        } catch (e: Exception) {
            // If the socket is closed intentionally, isRunning will be false.
            if (isRunning.get()) {
                Log.w(TAG, "Accept loop stopped unexpectedly", e)
            } else {
                Log.d(TAG, "Accept loop finished")
            }
        }
    }

    private fun handleClient(clientSocket: Socket) {
        var vsockFd: ParcelFileDescriptor? = null
        try {
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            // 1. Peek headers for auth check
            val buffer = ByteArray(4096)
            val bytesRead = clientIn.read(buffer)
            if (bytesRead == -1) return

            val headers = String(buffer, 0, bytesRead, StandardCharsets.UTF_8)

            if (!headers.contains(authCookie)) {
                Log.w(TAG, "Auth failed: Missing cookie")
                clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\nAccess Denied".toByteArray())
                return
            }

            // 2. Connect to VM (Silent retry until failure)
            vsockFd = connectWithRetry()

            if (vsockFd == null) {
                clientOut.write("HTTP/1.1 504 Gateway Timeout\r\n\r\nVM Not Ready".toByteArray())
                return
            }

            Log.d(TAG, "Client connected")

            // 3. Forward buffered headers first
            val vmOut = FileOutputStream(vsockFd.fileDescriptor)
            val vmIn = FileInputStream(vsockFd.fileDescriptor)

            vmOut.write(buffer, 0, bytesRead)
            vmOut.flush()

            // 4. Start bidirectional pipe
            val closeConnection = {
                try {
                    clientSocket.close()
                } catch (e: Exception) {
                    Log.v(TAG, "Error closing client socket", e)
                }
                if (vsockFd != null && vsockFd.fileDescriptor.valid()) {
                    try {
                        vsockFd.close()
                    } catch (e: Exception) {
                        Log.v(TAG, "Error closing vsock", e)
                    }
                }
            }

            val t1 = thread {
                pipe("Client->VM", clientIn, vmOut)
                closeConnection()
            }
            val t2 = thread {
                pipe("VM->Client", vmIn, clientOut)
                closeConnection()
            }

            t1.join()
            t2.join()

            Log.d(TAG, "Client disconnected")
        } catch (e: Exception) {
            Log.d(TAG, "Session ended: ${e.message}")
        } finally {
            try {
                clientSocket.close()
            } catch (e: Exception) {
                Log.v(TAG, "Error closing client socket", e)
            }
            if (vsockFd != null && vsockFd.fileDescriptor.valid()) {
                try {
                    vsockFd.close()
                } catch (e: Exception) {
                    Log.v(TAG, "Error closing vsock", e)
                }
            }
        }
    }

    // TODO(b/464250786): when a guest agent notifies the host when it is ready, we don't need to
    // keep trying until it is ready.
    private fun connectWithRetry(): ParcelFileDescriptor? {
        for (i in 1..MAX_RETRIES) {
            if (!isRunning.get()) return null

            var fd: ParcelFileDescriptor? = null
            try {
                fd = vm.connectVsock(vmPort.toLong())
                Log.d(TAG, "Connected vsock in AndroidToVmBridge as fd=${fd.fd}")
                return fd
            } catch (e: Exception) {
                val eIsFailedToConnect = e is VirtualMachineException && (e.cause?.message?.contains(Regex("""Failed to connect""")) == true)
                if (e is ErrnoException || eIsFailedToConnect) {
                    if (fd != null && fd.fileDescriptor.valid()) {
                        try {
                            fd.close()
                        } catch (_: Exception) {}
                    }

                    if (i == MAX_RETRIES) {
                        Log.e(TAG, "VM connection failed after $MAX_RETRIES attempts", e)
                        break
                    }
                    try {
                        Thread.sleep(Constants.adjustTimeout(RETRY_DELAY_MS))
                    } catch (_: InterruptedException) {}
                } else {
                    Log.e(TAG, "Unexpected error in connectWithRetry", e)
                    break
                }
            }
        }
        // This is now only called when TtydView is used, so console-only VM booting should be safe from aborts here.
        errorCallback("VM connection failed")
        return null
    }

    private fun pipe(direction: String, input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        var len: Int
        try {
            while (input.read(buf).also { len = it } != -1) {
                output.write(buf, 0, len)
                output.flush()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Pipe [$direction] closed: ${e.message}")
        }
    }
}
