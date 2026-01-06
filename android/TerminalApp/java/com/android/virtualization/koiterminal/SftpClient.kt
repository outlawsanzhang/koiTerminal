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

import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.IOException
import java.lang.ref.Cleaner
import java.nio.ByteBuffer
import java.util.AbstractList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * JNI-backed client for interacting with the guest VM's SFTP server over vsock.
 *
 * It detaches the raw file descriptor from the passed [ParcelFileDescriptor] and transfers full
 * ownership to the Rust JNI layer. The native layer is responsible for closing this socket FD under
 * all circumstances (success, timeout, or failure).
 *
 * This class is thread-safe and safe to call concurrently.
 *
 * @param pfd The parcel file descriptor. The client will assume ownership of this FD.
 * @param token The security token for verification.
 * @throws IOException if JNI initialization or handshake fails (e.g. timeout or bad token).
 */
class SftpClient(pfd: ParcelFileDescriptor, token: String) : AutoCloseable {
    private val nativePtr = AtomicLong(0L)
    private val closeLock = ReentrantReadWriteLock()
    private val nextTransferId = AtomicLong(1)

    fun generateTransferId(): Long = nextTransferId.getAndIncrement()

    private val cleanable: Cleaner.Cleanable

    init {
        var ptr = 0L
        var registeredCleanable: Cleaner.Cleanable? = null
        try {
            // nativeInit transfers ownership of pfd to the JNI Rust layer.
            // On success, it returns a non-zero heap pointer to the native state.
            // On failure (e.g. handshake timeout or token mismatch), JNI returns 0L.
            ptr = nativeInit(pfd, token)
            if (ptr == 0L) {
                throw IOException("Failed to initialize native SFTP client")
            }
            nativePtr.set(ptr)
            // Register with Cleaner as a fallback safety net. If close() is never called
            // by the owner, GC will trigger CleanupTask to call nativeClose and avoid leaking
            // native memory.
            cleanable = sCleaner.register(this, CleanupTask(ptr))
            registeredCleanable = cleanable
            Log.d(TAG, "Native SFTP client initialized successfully")
        } catch (t: Throwable) {
            if (registeredCleanable != null) {
                // If cleaner was registered, clean() will call nativeClose and unregister it,
                // preventing double-free when GC runs later.
                registeredCleanable.clean()
            } else if (ptr != 0L) {
                // Case 1: nativeInit succeeded (ptr != 0) but Java failed afterwards (e.g. OOM).
                // JNI owns the state, so we must call nativeClose to free the native memory.
                nativeClose(ptr)
            }
            throw t
        }
    }

    override fun close() {
        closeLock.writeLock().withLock {
            val ptr = nativePtr.getAndSet(0L)
            if (ptr != 0L) {
                cleanable.clean()
                Log.d(TAG, "Native SFTP client closed")
            }
        }
    }

    private class CleanupTask(private val ptr: Long) : Runnable {
        override fun run() {
            if (ptr != 0L) {
                nativeClose(ptr)
            }
        }
    }

    @Throws(IOException::class)
    fun listDir(path: String): List<SftpFile> {
        closeLock.readLock().withLock {
            val bytes = nativeListDir(getNativePtrOrThrow(), path) ?: return emptyList()
            return LazySftpFileList(ByteBuffer.wrap(bytes))
        }
    }

    private class LazySftpFileList(buffer: ByteBuffer) : AbstractList<SftpFile>() {
        private val fileInfoList = FileInfoList.getRootAsFileInfoList(buffer)

        override val size: Int = fileInfoList.entriesLength()

        override fun get(index: Int): SftpFile {
            val entry =
                fileInfoList.entries(index)
                    ?: throw IndexOutOfBoundsException("Index: $index, Size: $size")
            return SftpFile(
                name = entry.name() ?: "",
                size = entry.size(),
                isDir = entry.isDir(),
                lastModified = entry.lastModified(),
            )
        }
    }

    @Throws(IOException::class)
    fun stat(path: String): SftpFile? {
        closeLock.readLock().withLock {
            val bytes = nativeStat(getNativePtrOrThrow(), path) ?: return null
            if (bytes.isEmpty()) return null
            val entry = FileInfo.getRootAsFileInfo(ByteBuffer.wrap(bytes))
            return SftpFile(
                name = entry.name() ?: "",
                size = entry.size(),
                isDir = entry.isDir(),
                lastModified = entry.lastModified(),
            )
        }
    }

    /**
     * Synchronously reads the contents of the remote file at [path] into the [pfd] descriptor. This
     * method blocks until the read is complete.
     *
     * @param transferId A unique ID to identify this transfer, allowing it to be cancelled via
     *   [cancelTransfer].
     * @throws IOException if the JNI read fails or is interrupted/cancelled.
     */
    @Throws(IOException::class, SecurityException::class)
    fun readFile(path: String, pfd: ParcelFileDescriptor, transferId: Long) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeReadFile(ptr, path, pfd.fd, transferId)
        }
    }

    /**
     * Synchronously writes the contents of the local file (passed via [pfd]) to the remote file at
     * [path]. This method blocks until the write is complete.
     *
     * @param transferId A unique ID to identify this transfer, allowing it to be cancelled via
     *   [cancelTransfer].
     * @throws IOException if the JNI write fails or is interrupted/cancelled.
     */
    @Throws(IOException::class)
    fun writeFile(path: String, pfd: ParcelFileDescriptor, transferId: Long) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeWriteFile(ptr, path, pfd.fd, transferId)
        }
    }

    /**
     * Cancels an active read or write transfer associated with [transferId]. If JNI is currently
     * copying data under this ID, it will be interrupted immediately.
     */
    fun cancelTransfer(transferId: Long) {
        closeLock.readLock().withLock {
            val ptr = nativePtr.get()
            if (ptr != 0L) {
                nativeCancelTransfer(ptr, transferId)
            }
        }
    }

    @Throws(IOException::class)
    fun createDirectory(path: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeCreateDirectory(ptr, path)
        }
    }

    @Throws(IOException::class)
    fun createFile(path: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeCreateFile(ptr, path)
        }
    }

    @Throws(IOException::class)
    fun removeDirectory(path: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeRemoveDirectory(ptr, path)
        }
    }

    @Throws(IOException::class)
    fun removeFile(path: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeRemoveFile(ptr, path)
        }
    }

    @Throws(IOException::class)
    fun rename(oldPath: String, newPath: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeRename(ptr, oldPath, newPath)
        }
    }

    @Throws(IOException::class)
    fun copyFile(sourcePath: String, targetPath: String) {
        closeLock.readLock().withLock {
            val ptr = getNativePtrOrThrow()
            nativeCopyFile(ptr, sourcePath, targetPath)
        }
    }

    private fun getNativePtrOrThrow(): Long {
        val ptr = nativePtr.get()
        if (ptr == 0L) {
            throw IllegalStateException("SFTP client is closed")
        }
        return ptr
    }

    private external fun nativeListDir(ptr: Long, path: String): ByteArray?

    private external fun nativeStat(ptr: Long, path: String): ByteArray?

    private external fun nativeReadFile(ptr: Long, path: String, fd: Int, transferId: Long)

    private external fun nativeWriteFile(ptr: Long, path: String, fd: Int, transferId: Long)

    private external fun nativeCancelTransfer(ptr: Long, transferId: Long)

    private external fun nativeCreateDirectory(ptr: Long, path: String)

    private external fun nativeCreateFile(ptr: Long, path: String)

    private external fun nativeRemoveDirectory(ptr: Long, path: String)

    private external fun nativeRemoveFile(ptr: Long, path: String)

    private external fun nativeRename(ptr: Long, oldPath: String, newPath: String)

    private external fun nativeCopyFile(ptr: Long, sourcePath: String, targetPath: String)

    companion object {
        private const val TAG = "SftpClient"
        private val sCleaner = Cleaner.create()

        init {
            System.loadLibrary("sftp_client_jni")
        }

        @JvmStatic private external fun nativeInit(pfd: ParcelFileDescriptor, token: String): Long

        @JvmStatic private external fun nativeClose(ptr: Long)
    }
}

data class SftpFile(val name: String, val size: Long, val isDir: Boolean, val lastModified: Long)
