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

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.util.Log
import android.webkit.MimeTypeMap
import com.android.internal.util.Preconditions
import com.android.system.virtualmachine.flags.Flags
import com.android.virtualization.debian.aidl.RecentFileInfo
import com.android.virtualization.debian.aidl.SearchFileInfo
import com.android.virtualization.koiterminal.new2.core.VmController
import com.android.virtualization.terminal.GuestPathSanitizer
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Implements the [DocumentsProvider] to serve the guest VM's filesystem to the DocumentsUI.
 *
 * This class retrieves the active [SftpClient] dynamically from [VmController] to execute queries.
 * The client's lifecycle and resource cleanup are managed by the VM lifecycle controllers.
 *
 * Override methods like [queryRoots], [queryDocument], and [queryChildDocuments] are invoked by the
 * framework on arbitrary Binder threads. File streaming operations, like [openDocument], must
 * offload heavy network and JNI disk I/O to background worker threads or coroutine dispatchers to
 * avoid blocking the Binder thread pool.
 */
class GuestDocumentsProvider : DocumentsProvider() {

    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val activeWrites = ConcurrentHashMap<String, Job>()
    private lateinit var cleanupJob: Job

    private class WriteSession(val resolvedPath: String, val tmpFile: File) {
        @Volatile var isDeleted: Boolean = false
    }

    private val activeWriteSessions = ConcurrentHashMap<String, MutableList<WriteSession>>()

    override fun onCreate(): Boolean {
        Log.d(TAG, "GuestDocumentsProvider onCreate")
        val ctx = context ?: return true
        // Clean up any leftover shared_tmp directory from previous crashed sessions in the
        // background. Deleting the entire directory guarantees that if the SELinux label was reset
        // by restorecon, it'll be recreated with the correct vmlauncher_app_shared_tmp_file label.
        cleanupJob =
            providerScope.launch(ioDispatcher) {
                val sharedTmp = File(ctx.cacheDir, SHARED_TMP_DIR_NAME)
                if (sharedTmp.exists()) {
                    if (!sharedTmp.deleteRecursively()) {
                        Log.w(TAG, "Failed to delete leftover shared_tmp directory")
                    }
                }
            }

        // Observe SFTP client state changes and notify the system that roots and root child
        // documents have changed.
        providerScope.launch {
            VmController.sftpClient.collect { client: SftpClient? ->
                Log.d(
                    TAG,
                    "SFTP client state changed: isConnected=${client != null}. Notifying roots and child documents changed.",
                )
                ctx.contentResolver.notifyChange(
                    DocumentsContract.buildRootsUri(Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY),
                    null,
                )
                notifyChildDocumentsChange(ctx, ROOT_DOCUMENT_ID)
            }
        }

        // Observe guest file system mutation events and notify DocumentsUI of dynamic folder
        // updates.
        providerScope.launch(ioDispatcher) {
            VmController.fileSystemEvents.collect { parentPaths ->
                try {
                    Log.d(TAG, "Received file system events for ${parentPaths.size} directories")
                    for (guestPath in parentPaths) {
                        try {
                            val validPath = getCanonicalPath(guestPath)
                            notifyChildDocumentsChange(ctx, validPath)
                            notifyDocumentChange(ctx, validPath)
                        } catch (e: IllegalArgumentException) {
                            Log.w(TAG, "Ignored unauthorized or invalid filesystem event path")
                        }
                    }
                } catch (e: RuntimeException) {
                    if (e is CancellationException) throw e
                    Log.e(
                        TAG,
                        "Error updating DocumentsUI on file system event: " + e.javaClass.simpleName,
                    )
                }
            }
        }
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        Log.d(TAG, "queryRoots")
        val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val ctx = context ?: return cursor
        if (!Flags.guestFileSharing() || !InstalledImage.getDefault(ctx).isInstalled()) {
            Log.d(TAG, "Guest file sharing is disabled or VM is not installed. Hiding root.")
            return cursor
        }
        val rootTitle = ctx.getString(R.string.guest_documents_root_title)

        cursor.newRow().apply {
            add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
            add(DocumentsContract.Root.COLUMN_TITLE, rootTitle)
            add(
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.FLAG_SUPPORTS_CREATE or
                    DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD or
                    DocumentsContract.Root.FLAG_SUPPORTS_RECENTS or
                    DocumentsContract.Root.FLAG_SUPPORTS_SEARCH,
            )
            add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID)
            add(DocumentsContract.Root.COLUMN_ICON, R.drawable.ic_linux)
        }
        return cursor
    }

    override fun queryRecentDocuments(
        rootId: String,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        signal: CancellationSignal?,
    ): Cursor {
        Log.d(TAG, "queryRecentDocuments")
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val ctx = context ?: return cursor

        if (rootId != ROOT_ID) {
            return cursor
        }

        val recentsUri =
            DocumentsContract.buildRecentDocumentsUri(
                Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY,
                rootId,
            )
        cursor.setNotificationUri(ctx.contentResolver, recentsUri)

        val limit = extractLimitAndSetHonoredArgs(cursor, queryArgs, DEFAULT_RECENT_DOCUMENTS_LIMIT)

        signal?.throwIfCanceled()

        val recentFiles =
            try {
                runBlockingWithSignal(signal, QUERY_RECENTS_TIMEOUT_MS) {
                    VmController.queryRecentFiles(HOME_DIR, limit)
                }
            } catch (e: OperationCanceledException) {
                throw e
            } catch (e: CancellationException) {
                throw OperationCanceledException("Query aborted by caller")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to query recent documents: " + e.javaClass.simpleName)
                null
            }

        if (recentFiles == null) {
            val extras = cursor.extras ?: Bundle()
            extras.putString(
                DocumentsContract.EXTRA_INFO,
                ctx.getString(R.string.guest_documents_unavailable),
            )
            cursor.extras = extras
            return cursor
        }

        for (file in recentFiles) {
            cursor.newRow().populateFromRecentFileInfo(file)
        }

        return cursor
    }

    override fun queryDocument(documentId: String?, projection: Array<out String>?): Cursor {

        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val ctx = context ?: return cursor
        val id = documentId ?: ROOT_DOCUMENT_ID

        val selfUri =
            DocumentsContract.buildDocumentUri(Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY, id)
        cursor.setNotificationUri(ctx.contentResolver, selfUri)

        if (id == ROOT_DOCUMENT_ID) {
            val rootTitle = ctx.getString(R.string.guest_documents_root_title)
            cursor.newRow().apply {
                add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID)
                add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, rootTitle)
                add(
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                )
                add(
                    DocumentsContract.Document.COLUMN_FLAGS,
                    DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                        DocumentsContract.Document.FLAG_SUPPORTS_SUBTREE_SEARCH,
                )
                add(DocumentsContract.Document.COLUMN_SIZE, null)
                add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, 0L)
            }
            return cursor
        }

        val client = getSftpClient()
        if (client == null) {
            throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))
        }

        val resolvedPath = getCanonicalPath(id)
        try {
            val file = client.stat(resolvedPath)
            if (file == null) {
                throw FileNotFoundException("File not found")
            }
            cursor.newRow().populateFromFile(file, resolvedPath)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to query document: " + e.javaClass.simpleName)
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String?,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val ctx = context ?: return cursor

        val parentId = parentDocumentId ?: ROOT_DOCUMENT_ID
        val parentUri =
            DocumentsContract.buildChildDocumentsUri(
                Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY,
                parentId,
            )
        cursor.setNotificationUri(ctx.contentResolver, parentUri)

        val client = getSftpClient()
        if (client == null) {
            // Return empty list of files, but set EXTRA_INFO to display the status message in the
            // UI
            val extras = Bundle()
            val msg = ctx.getString(R.string.guest_documents_unavailable)
            extras.putString(DocumentsContract.EXTRA_INFO, msg)
            cursor.setExtras(extras)
            return cursor
        }

        val resolvedPath = getCanonicalPath(parentId)
        try {
            val files = client.listDir(resolvedPath)
            val baseResolvedPath = resolvedPath.removeSuffix("/")
            for (file in files) {
                val childId = "$baseResolvedPath/${file.name}"
                cursor.newRow().populateFromFile(file, childId)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query child documents: " + e.javaClass.simpleName)
            val extras = Bundle()
            val msg = ctx.getString(R.string.guest_documents_failed_to_load)
            extras.putString(DocumentsContract.EXTRA_INFO, msg)
            cursor.setExtras(extras)
        }
        return cursor
    }

    override fun querySearchDocuments(
        rootId: String,
        projection: Array<out String>?,
        queryArgs: Bundle,
    ): Cursor {
        Preconditions.checkNotNull(queryArgs, "queryArgs can not be null")
        return querySearchDocuments(
            parentDocumentId = rootId,
            query = queryArgs.getString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, ""),
            projection = projection,
            queryArgs = queryArgs,
            signal = null,
        )
    }

    override fun querySearchDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        queryArgs: Bundle,
        signal: CancellationSignal?,
    ): Cursor {
        Preconditions.checkNotNull(queryArgs, "queryArgs can not be null")
        return querySearchDocuments(
            parentDocumentId = parentDocumentId,
            query = queryArgs.getString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, ""),
            projection = projection,
            queryArgs = queryArgs,
            signal = signal,
        )
    }

    private fun querySearchDocuments(
        parentDocumentId: String,
        query: String,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        signal: CancellationSignal?,
    ): Cursor {
        Log.d(TAG, "querySearchDocuments")
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val ctx = context ?: return cursor

        val searchUri =
            DocumentsContract.buildSearchDocumentsUri(
                Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY,
                ROOT_ID,
                query,
            )
        cursor.setNotificationUri(ctx.contentResolver, searchUri)
        val limit = extractLimitAndSetHonoredArgs(cursor, queryArgs, DEFAULT_SEARCH_DOCUMENTS_LIMIT)

        val parentId = if (parentDocumentId == ROOT_ID) ROOT_DOCUMENT_ID else parentDocumentId
        val resolvedPath = getCanonicalPath(parentId)
        val searchFiles =
            try {
                runBlockingWithSignal(signal, QUERY_SEARCH_TIMEOUT_MS) {
                    VmController.querySearchFiles(resolvedPath, query, limit)
                }
            } catch (e: OperationCanceledException) {
                throw e
            } catch (e: CancellationException) {
                throw OperationCanceledException("Query aborted by caller")
            } catch (e: OperationCanceledException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to query search documents: " + e.javaClass.simpleName)
                null
            }

        if (searchFiles == null) {
            attachUnavailableInfo(cursor, ctx)
            return cursor
        }

        for (file in searchFiles) {
            cursor.newRow().populateFromSearchFileInfo(file)
        }
        return cursor
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        Log.d(TAG, "isChildDocument")
        try {
            val parentPath = getCanonicalPath(parentDocumentId)
            val childPath = getCanonicalPath(documentId)
            if (parentPath == childPath) {
                return true
            }
            val parentPrefix = if (parentPath.endsWith("/")) parentPath else "$parentPath/"
            return childPath.startsWith(parentPrefix)
        } catch (e: IllegalArgumentException) {
            return false
        }
    }

    override fun findDocumentPath(
        parentDocumentId: String?,
        childDocumentId: String?,
    ): DocumentsContract.Path? {
        Log.d(TAG, "findDocumentPath")
        try {
            if (childDocumentId == null) {
                return null
            }
            // Validate childDocumentId by resolving its canonical path
            getCanonicalPath(childDocumentId)

            if (parentDocumentId != null) {
                val isIdentical =
                    (parentDocumentId == childDocumentId) ||
                        (getCanonicalPath(parentDocumentId) == getCanonicalPath(childDocumentId))
                if (!isIdentical && !isChildDocument(parentDocumentId, childDocumentId)) {
                    return null
                }
            }

            val pathList = mutableListOf<String>()
            var current: String = childDocumentId
            while (true) {
                val mappedId =
                    if (current == HOME_DIR || current == ROOT_DOCUMENT_ID) ROOT_DOCUMENT_ID
                    else current
                pathList.add(mappedId)

                val mappedParentId =
                    if (parentDocumentId == HOME_DIR) ROOT_DOCUMENT_ID else parentDocumentId
                if (mappedId == mappedParentId || mappedId == ROOT_DOCUMENT_ID) {
                    break
                }

                val lastSlashIndex = current.lastIndexOf('/')
                if (lastSlashIndex <= 0) {
                    break
                }
                current = current.substring(0, lastSlashIndex)
            }
            pathList.reverse()

            val rootId =
                if (pathList.isNotEmpty() && pathList.first() == ROOT_DOCUMENT_ID) ROOT_ID else null
            return DocumentsContract.Path(rootId, pathList)
        } catch (e: Exception) {
            return null
        }
    }

    private fun isValidDisplayName(name: String): Boolean =
        GuestPathSanitizer.isValidSegmentName(name)

    private fun getCanonicalPath(documentId: String): String {
        if (documentId == ROOT_DOCUMENT_ID) {
            return HOME_DIR
        }
        if (!GuestPathSanitizer.isUnderHome(documentId)) {
            throw IllegalArgumentException("Invalid document ID: $documentId")
        }
        val normalized = Path.of(documentId).normalize().toString()
        if (normalized != HOME_DIR) {
            val relative = normalized.removePrefix("$HOME_DIR/")
            for (c in relative.split('/')) {
                if (!isValidDisplayName(c)) {
                    throw IllegalArgumentException("Invalid document ID: $documentId")
                }
            }
        }
        return normalized
    }

    private fun getMimeType(filename: String): String {
        // We avoid MimeTypeMap.getFileExtensionFromUrl() because it expects a fully-formatted URL.
        // If a filename contains special characters (such as spaces, hashes '#', or question marks
        // '?'),
        // the URL parsing fails and returns an empty extension, failing to resolve the MIME type.
        val extension = filename.substringAfterLast('.', "")
        if (extension.isNotEmpty()) {
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
            if (type != null) {
                return type
            }
        }
        return "application/octet-stream"
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        Log.d(TAG, "openDocument with mode: $mode")
        signal?.throwIfCanceled()

        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val resolvedPath = getCanonicalPath(documentId)

        val flags = ParcelFileDescriptor.parseMode(mode)
        val accessMode = flags and ParcelFileDescriptor.MODE_READ_WRITE
        val isWrite =
            accessMode == ParcelFileDescriptor.MODE_WRITE_ONLY ||
                accessMode == ParcelFileDescriptor.MODE_READ_WRITE
        val isRead =
            accessMode == ParcelFileDescriptor.MODE_READ_ONLY ||
                accessMode == ParcelFileDescriptor.MODE_READ_WRITE

        return if (isRead && !isWrite) {
            readFile(resolvedPath, client, signal)
        } else if (isWrite) {
            // Support all write modes (w, wt, wa, rw, rwt)
            writeFile(resolvedPath, mode, client, signal)
        } else {
            throw IllegalArgumentException("Invalid mode: $mode")
        }
    }

    /**
     * Synchronizes with any active background writes, downloads the VM file to a local temp file
     * synchronously, unlinks the file path, and returns a read-only seekable File Descriptor.
     */
    @Throws(FileNotFoundException::class, SecurityException::class)
    private fun readFile(
        resolvedPath: String,
        client: SftpClient,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        waitForActiveWrite(resolvedPath, signal)

        val ctx = context ?: throw FileNotFoundException("Context is null")
        val tmpFile = createTmpFile(ctx, READ_TMP_FILE_PREFIX)

        try {
            saveTmpVmFile(client, resolvedPath, tmpFile, signal)
            return openAndUnlinkTmpFile(tmpFile)
        } catch (e: Exception) {
            // Clean up if download or open failed
            if (tmpFile.exists() && !tmpFile.delete()) {
                Log.w(TAG, "Failed to delete tmp file")
            }
            throw e
        }
    }

    @Throws(FileNotFoundException::class, OperationCanceledException::class)
    private fun saveTmpVmFile(
        client: SftpClient,
        resolvedPath: String,
        tmpFile: File,
        signal: CancellationSignal?,
    ) {
        var pfdWrite: ParcelFileDescriptor? = null
        try {
            pfdWrite =
                ParcelFileDescriptor.open(
                    tmpFile,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                        ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE,
                )

            val transferId = client.generateTransferId()
            // Register cancellation: trigger native JNI abort and close the descriptor
            signal?.setOnCancelListener {
                client.cancelTransfer(transferId)
                try {
                    pfdWrite?.close()
                } catch (e: IOException) {
                    // Ignore
                }
            }
            signal?.throwIfCanceled()

            // Blocks synchronously. Aborted immediately if signal triggers cancelTransfer.
            client.readFile(resolvedPath, pfdWrite, transferId)

            signal?.throwIfCanceled()
        } catch (e: Exception) {
            if (signal?.isCanceled == true) {
                throw OperationCanceledException("Read aborted by caller")
            }
            throw FileNotFoundException("Save failed or timed out: ${e.message}")
        } finally {
            signal?.setOnCancelListener(null)
            try {
                pfdWrite?.close()
            } catch (e: IOException) {
                // Ignore
            }
        }
    }

    /**
     * Blocks the calling thread (with a defensive timeout) if there is an active background write
     * for the given [resolvedPath], ensuring read-after-write consistency.
     */
    @Throws(FileNotFoundException::class, OperationCanceledException::class)
    private fun waitForActiveWrite(resolvedPath: String, signal: CancellationSignal?) {
        while (true) {
            signal?.throwIfCanceled()
            val job = activeWrites[resolvedPath] ?: break
            Log.i(TAG, "Waiting for active write to complete before opening file")
            try {
                val completed =
                    runBlockingWithSignal(signal, WRITE_COMPLETION_WAIT_TIMEOUT_MS) {
                        job.join()
                        true
                    }
                if (completed == null) {
                    Log.e(TAG, "Timed out waiting for active write to complete; aborting request")
                    throw FileNotFoundException("Timeout waiting for active write to complete")
                }
            } catch (e: CancellationException) {
                throw OperationCanceledException("Wait aborted by caller")
            }
        }
    }

    @Throws(FileNotFoundException::class)
    private fun openAndUnlinkTmpFile(tmpFile: File): ParcelFileDescriptor {
        val pfdRead =
            try {
                ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: FileNotFoundException) {
                throw FileNotFoundException("Failed to open read tmp: ${e.message}")
            }
        // Unlink the file immediately. The descriptor remains readable/seekable.
        if (!tmpFile.delete()) {
            Log.w(TAG, "Failed to delete tmp file")
        }
        return pfdRead
    }

    private fun writeFile(
        resolvedPath: String,
        mode: String,
        client: SftpClient,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        // Synchronize with any active writes to prevent overlapping write conflicts
        waitForActiveWrite(resolvedPath, signal)

        val ctx = context ?: throw FileNotFoundException("Context is unavailable")
        val tmpFile = createTmpFile(ctx, WRITE_TMP_FILE_PREFIX)
        val session = WriteSession(resolvedPath, tmpFile)

        var success = false
        try {
            activeWriteSessions.compute(resolvedPath) { _, list ->
                val l = list ?: java.util.Collections.synchronizedList(mutableListOf())
                l.add(session)
                l
            }

            val flags = ParcelFileDescriptor.parseMode(mode)
            val isTruncate = (flags and ParcelFileDescriptor.MODE_TRUNCATE) != 0

            // Pre-populate the temp file if this is a non-truncating write-back
            if (!isTruncate) {
                prepopulateTmpFile(client, resolvedPath, tmpFile, signal)
            }

            val handler = Handler(Looper.getMainLooper())
            val listener = createWriteOnCloseListener(session, client)

            val pfd = ParcelFileDescriptor.open(tmpFile, flags, handler, listener)
            success = true
            return pfd
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open document for write: " + e.javaClass.simpleName)
            if (e is OperationCanceledException || e is SecurityException) {
                throw e
            }
            throw FileNotFoundException(
                "Failed to open document for write: " + e.javaClass.simpleName
            )
        } finally {
            if (!success) {
                removeWriteSession(resolvedPath, session)
                tmpFile.delete()
            }
        }
    }

    /** Downloads the remote file to the local cache if it exists on the VM. */
    private fun prepopulateTmpFile(
        client: SftpClient,
        resolvedPath: String,
        tmpFile: File,
        signal: CancellationSignal?,
    ) {
        signal?.throwIfCanceled()
        // client.stat returns null if the file is not found (NoSuchFile).
        // Other errors (e.g. connection lost) throw IOException and must propagate.
        val exists = client.stat(resolvedPath) != null
        signal?.throwIfCanceled()

        if (exists) {
            Log.d(TAG, "Pre-populating write cache for non-truncating mode")
            saveTmpVmFile(client, resolvedPath, tmpFile, signal)
        }
    }

    /**
     * Creates an OnCloseListener that triggers the background upload when the writing app closes
     * the descriptor.
     */
    private fun createWriteOnCloseListener(
        session: WriteSession,
        client: SftpClient,
    ): ParcelFileDescriptor.OnCloseListener {
        return ParcelFileDescriptor.OnCloseListener { e ->
            // Remove this closed session from the registry
            removeWriteSession(session.resolvedPath, session)

            // Check if the session was flagged as deleted during the write
            if (e != null || session.isDeleted) {
                if (e != null) {
                    Log.e(TAG, "File closed with error; aborting write: " + e.javaClass.simpleName)
                } else {
                    Log.i(TAG, "File was deleted during write; discarding write-back")
                }
                providerScope.launch(ioDispatcher) {
                    // Clean up the temp cache file immediately
                    if (session.tmpFile.exists() && !session.tmpFile.delete()) {
                        Log.w(TAG, "Failed to delete tmp file on abort/deletion")
                    }
                }
                return@OnCloseListener
            }

            // Otherwise, proceed with normal upload
            val previousJob = activeWrites[session.resolvedPath]
            // Since tempFile is fully pre-populated, we always overwrite (truncate)
            // the remote file on upload.
            val job = writeFileAsync(session.resolvedPath, session.tmpFile, client, previousJob)
            activeWrites[session.resolvedPath] = job
            job.start()
        }
    }

    /**
     * Spawns a background coroutine to write the cached [tmpFile] back to the guest VM.
     *
     * We use [CoroutineStart.LAZY] to guarantee that the [Job] is registered in the [activeWrites]
     * map *before* the coroutine starts executing, preventing a race condition where a very fast
     * write completes and clears itself from the map before the main thread can register it.
     */
    private fun writeFileAsync(
        resolvedPath: String,
        tmpFile: File,
        client: SftpClient,
        previousJob: Job?,
    ): Job {
        return providerScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            // Coalesce writes sequentially. JNI writes are blocking and cannot be
            // immediately cancelled without closing the client, so we cancel the previous
            // job but join it under NonCancellable to ensure it finishes its current write.
            if (previousJob != null) {
                Log.i(TAG, "Queuing write: waiting for previous write to complete")
                previousJob.cancel()
                withContext(NonCancellable) { previousJob.join() }
            }

            // If a newer write request cancelled us while we were waiting, abort now
            // before initiating another expensive and redundant JNI write.
            ensureActive()

            val transferId = client.generateTransferId()
            // If the coroutine is cancelled during execution, trigger JNI cancellation
            coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    client.cancelTransfer(transferId)
                }
            }

            try {
                Log.d(TAG, "Starting write")
                ParcelFileDescriptor.open(tmpFile, ParcelFileDescriptor.MODE_READ_ONLY).use {
                    readPfd ->
                    client.writeFile(resolvedPath, readPfd, transferId)
                }
                ensureActive()
                Log.d(TAG, "Successfully written")
                notifyParentAndRecentsChanged(resolvedPath)
            } catch (e: CancellationException) {
                Log.d(TAG, "Write cancelled cleanly")
                throw e
            } catch (writeEx: Exception) {
                Log.e(TAG, "Failed to write: " + writeEx.javaClass.simpleName)
            } finally {
                // Only remove ourselves if we are still the active job
                activeWrites.remove(resolvedPath, coroutineContext[Job])
                if (!tmpFile.delete()) {
                    Log.w(TAG, "Failed to delete tmp file")
                }
            }
        }
    }

    @Throws(FileNotFoundException::class)
    private fun createTmpFile(ctx: Context, prefix: String): File {
        runBlocking { cleanupJob.join() }
        return try {
            File.createTempFile(prefix, TMP_FILE_SUFFIX, getSharedTmpDir(ctx))
        } catch (e: IOException) {
            throw FileNotFoundException("Failed to create tmp file: ${e.message}")
        }
    }

    private fun getSharedTmpDir(ctx: Context): File {
        val sharedTmpDir = File(ctx.cacheDir, SHARED_TMP_DIR_NAME)
        if (sharedTmpDir.exists() && !sharedTmpDir.isDirectory) {
            sharedTmpDir.delete()
        }
        if (!sharedTmpDir.exists()) {
            sharedTmpDir.mkdir()
            sharedTmpDir.setReadable(true, true)
            sharedTmpDir.setWritable(true, true)
            sharedTmpDir.setExecutable(true, true)
        }
        return sharedTmpDir
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String {
        Log.d(TAG, "createDocument")
        if (!isValidDisplayName(displayName)) {
            throw IllegalArgumentException("Invalid display name")
        }

        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val parentPath = getCanonicalPath(parentDocumentId)

        try {
            val newPath = buildUniquePath(client, parentPath, displayName)
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                client.createDirectory(newPath)
            } else {
                client.createFile(newPath)
            }
            notifyParentAndRecentsChanged(newPath)
            return newPath
        } catch (e: SecurityException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to create document: " + e.javaClass.simpleName)
        }
    }

    @Throws(FileNotFoundException::class)
    override fun deleteDocument(documentId: String) {
        Log.d(TAG, "deleteDocument")
        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val resolvedPath = getCanonicalPath(documentId)
        if (resolvedPath == HOME_DIR) {
            throw SecurityException("Cannot delete the home directory")
        }

        // Cancel any active background writes for this path (or children if it's a directory)
        cancelAndJoinActiveWritesForPath(resolvedPath)

        // Flag all active write sessions for this path (or children) as deleted
        for ((path, sessions) in activeWriteSessions) {
            if (path == resolvedPath || path.startsWith("$resolvedPath/")) {
                synchronized(sessions) {
                    for (session in sessions) {
                        session.isDeleted = true
                    }
                }
            }
        }

        try {
            val file =
                client.stat(resolvedPath) ?: throw FileNotFoundException("Document not found")

            deleteDocumentRecursive(client, resolvedPath, file.isDir)

            notifyParentAndRecentsChanged(resolvedPath)
            notifyDocumentChange(ctx, resolvedPath)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to delete document: " + e.javaClass.simpleName)
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        Log.d(TAG, "renameDocument")
        if (!isValidDisplayName(displayName)) {
            throw IllegalArgumentException("Invalid display name")
        }

        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val oldPath = getCanonicalPath(documentId)
        if (oldPath == HOME_DIR) {
            throw SecurityException("Cannot rename the home directory")
        }

        // Abort if there are active write sessions on the file or its children
        val hasActiveSession =
            activeWriteSessions.keys.any { path -> path == oldPath || path.startsWith("$oldPath/") }
        if (hasActiveSession) {
            throw IllegalStateException("File or directory is currently open for writing")
        }

        val oldFile = File(oldPath)
        val parentPath = oldFile.parent ?: throw FileNotFoundException("No parent directory")
        val newPath = File(parentPath, displayName).path

        // Wait for active writes to finish
        waitForActiveWritesForPath(oldPath)

        try {
            client.rename(oldPath, newPath)

            notifyParentAndRecentsChanged(oldPath)
            notifyDocumentChange(ctx, oldPath)
            notifyDocumentChange(ctx, newPath)

            return newPath
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to rename document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to rename document: " + e.javaClass.simpleName)
        }
    }

    /** Resolves the target path for a move operation and awaits any active writes to complete. */
    private fun resolveDestinationPathAndAwaitActiveWrites(
        sourcePath: String,
        targetParentDocumentId: String,
    ): String {
        val targetParentPath = getCanonicalPath(targetParentDocumentId)
        val displayName = File(sourcePath).name
        val targetPath = File(targetParentPath, displayName).path
        waitForActiveWritesForPath(targetPath)
        return targetPath
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String,
    ): String {
        Log.d(TAG, "moveDocument")
        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val sourcePath = getCanonicalPath(sourceDocumentId)
        if (sourcePath == HOME_DIR) {
            throw SecurityException("Cannot move the home directory")
        }

        // Abort if there are active write sessions on the file or its children
        val hasActiveSession =
            activeWriteSessions.keys.any { path ->
                path == sourcePath || path.startsWith("$sourcePath/")
            }
        if (hasActiveSession) {
            throw IllegalStateException("File or directory is currently open for writing")
        }

        val targetPath =
            resolveDestinationPathAndAwaitActiveWrites(sourcePath, targetParentDocumentId)

        if (sourcePath == targetPath) {
            return targetPath
        }

        // Wait for active writes to finish
        waitForActiveWritesForPath(sourcePath)

        try {
            client.rename(sourcePath, targetPath)

            notifyChildDocumentsChange(ctx, sourceParentDocumentId)
            notifyChildDocumentsChange(ctx, targetParentDocumentId)
            notifyDocumentChange(ctx, sourcePath)
            notifyDocumentChange(ctx, targetPath)

            return targetPath
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to move document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to move document: " + e.javaClass.simpleName)
        }
    }

    private fun buildUniquePath(
        client: SftpClient,
        parentPath: String,
        displayName: String,
    ): String {
        var name = displayName
        var ext = ""
        val lastDot = displayName.lastIndexOf('.')
        if (lastDot > 0) {
            name = displayName.substring(0, lastDot)
            ext = displayName.substring(lastDot)
        }

        var suffix = 0
        while (true) {
            val candidateName = if (suffix == 0) displayName else "$name ($suffix)$ext"
            val candidatePath = File(parentPath, candidateName).path
            val hasActiveWrite = activeWrites.containsKey(candidatePath)
            val hasActiveSession = activeWriteSessions.containsKey(candidatePath)
            if (!hasActiveWrite && !hasActiveSession && client.stat(candidatePath) == null) {
                return candidatePath
            }
            suffix++
        }
    }

    override fun copyDocument(sourceDocumentId: String, targetParentDocumentId: String): String {
        Log.d(TAG, "copyDocument")
        val ctx = context ?: throw FileNotFoundException("Context is null")
        val client =
            getSftpClient()
                ?: throw FileNotFoundException(ctx.getString(R.string.guest_documents_unavailable))

        val sourcePath = getCanonicalPath(sourceDocumentId)
        val targetParentPath = getCanonicalPath(targetParentDocumentId)
        val displayName = File(sourcePath).name
        // Wait for active writes on source to ensure consistency
        waitForActiveWritesForPath(sourcePath)

        try {
            val targetPath = buildUniquePath(client, targetParentPath, displayName)
            client.copyFile(sourcePath, targetPath)
            notifyChildDocumentsChange(ctx, targetParentDocumentId)
            notifyDocumentChange(ctx, targetPath)
            return targetPath
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy document: " + e.javaClass.simpleName)
            throw FileNotFoundException("Failed to copy document: " + e.message)
        }
    }

    private fun deleteDocumentRecursive(client: SftpClient, path: String, isDir: Boolean) {
        if (isDir) {
            val children = client.listDir(path)
            for (child in children) {
                val childPath = "$path/${child.name}"
                deleteDocumentRecursive(client, childPath, child.isDir)
            }
            client.removeDirectory(path)
        } else {
            client.removeFile(path)
        }
    }

    private fun cancelAndJoinActiveWritesForPath(resolvedPath: String) {
        val jobsToJoin = mutableListOf<Job>()
        val iterator = activeWrites.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val writePath = entry.key
            if (writePath == resolvedPath || writePath.startsWith("$resolvedPath/")) {
                entry.value.cancel()
                jobsToJoin.add(entry.value)
                iterator.remove()
            }
        }
        if (jobsToJoin.isEmpty()) return

        runBlocking {
            withTimeoutOrNull(DELETE_COMPLETION_WAIT_TIMEOUT_MS) {
                withContext(NonCancellable) { jobsToJoin.forEach { it.join() } }
            }
        }
    }

    private fun waitForActiveWritesForPath(resolvedPath: String) {
        val jobsToJoin = mutableListOf<Job>()
        for ((writePath, job) in activeWrites) {
            if (writePath == resolvedPath || writePath.startsWith("$resolvedPath/")) {
                jobsToJoin.add(job)
            }
        }
        if (jobsToJoin.isEmpty()) return

        runBlocking {
            val completed =
                withTimeoutOrNull(WRITE_COMPLETION_WAIT_TIMEOUT_MS) {
                    jobsToJoin.forEach { it.join() }
                    true
                }
            if (completed == null) {
                Log.e(TAG, "Timed out waiting for active writes to complete; aborting request")
                throw FileNotFoundException("Timeout waiting for active writes to complete")
            }
        }
    }

    private fun extractLimitAndSetHonoredArgs(
        cursor: MatrixCursor,
        queryArgs: Bundle?,
        defaultLimit: Int,
    ): Int {
        if (queryArgs != null && queryArgs.containsKey(ContentResolver.QUERY_ARG_LIMIT)) {
            val limit = queryArgs.getInt(ContentResolver.QUERY_ARG_LIMIT, defaultLimit)
            val extras = Bundle().apply { cursor.extras?.let { putAll(it) } }
            extras.putStringArray(
                ContentResolver.EXTRA_HONORED_ARGS,
                arrayOf(ContentResolver.QUERY_ARG_LIMIT),
            )
            cursor.extras = extras
            return limit
        }
        return defaultLimit
    }

    private fun attachUnavailableInfo(cursor: MatrixCursor, ctx: Context) {
        val extras = Bundle().apply { cursor.extras?.let { putAll(it) } }
        extras.putString(
            DocumentsContract.EXTRA_INFO,
            ctx.getString(R.string.guest_documents_unavailable),
        )
        cursor.extras = extras
    }

    private fun MatrixCursor.RowBuilder.populateDocumentRow(
        documentId: String,
        displayName: String,
        isDir: Boolean,
        size: Long,
        lastModifiedMs: Long,
    ) {
        add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, documentId)
        add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, displayName)
        add(
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            if (isDir) DocumentsContract.Document.MIME_TYPE_DIR else getMimeType(displayName),
        )
        add(
            DocumentsContract.Document.COLUMN_FLAGS,
            if (isDir) {
                var flags =
                    DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                        DocumentsContract.Document.FLAG_SUPPORTS_SUBTREE_SEARCH
                if (documentId != HOME_DIR) {
                    flags =
                        flags or
                            DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                            DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                            DocumentsContract.Document.FLAG_SUPPORTS_MOVE
                }
                flags
            } else {
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME or
                    DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
                    DocumentsContract.Document.FLAG_SUPPORTS_COPY
            },
        )
        add(DocumentsContract.Document.COLUMN_SIZE, if (isDir) null else size)
        add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, lastModifiedMs)
    }

    private fun MatrixCursor.RowBuilder.populateFromFile(file: SftpFile, documentId: String) {
        populateDocumentRow(
            documentId = documentId,
            displayName = file.name,
            isDir = file.isDir,
            size = file.size,
            lastModifiedMs = file.lastModified * MILLIS_PER_SECOND,
        )
    }

    private fun MatrixCursor.RowBuilder.populateFromSearchFileInfo(file: SearchFileInfo) {
        val name = File(file.path).name
        populateDocumentRow(
            documentId = file.path,
            displayName = name,
            isDir = file.isDir,
            size = file.size,
            lastModifiedMs = file.lastModifiedMs,
        )
    }

    private fun MatrixCursor.RowBuilder.populateFromRecentFileInfo(file: RecentFileInfo) {
        val displayName = File(file.path).name
        populateDocumentRow(
            documentId = file.path,
            displayName = displayName,
            isDir = false,
            size = file.size,
            lastModifiedMs = file.lastModifiedMs,
        )
    }

    private fun notifyDocumentChange(ctx: Context, documentIdOrPath: String) {
        val docId = if (documentIdOrPath == HOME_DIR) ROOT_DOCUMENT_ID else documentIdOrPath
        val uri =
            DocumentsContract.buildDocumentUri(Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY, docId)
        ctx.contentResolver.notifyChange(uri, null)
    }

    private fun notifyChildDocumentsChange(ctx: Context, parentDocOrPath: String) {
        val parentDocId = if (parentDocOrPath == HOME_DIR) ROOT_DOCUMENT_ID else parentDocOrPath
        val uri =
            DocumentsContract.buildChildDocumentsUri(
                Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY,
                parentDocId,
            )
        ctx.contentResolver.notifyChange(uri, null)

        val recentsUri =
            DocumentsContract.buildRecentDocumentsUri(
                Constants.GUEST_DOCUMENTS_PROVIDER_AUTHORITY,
                ROOT_ID,
            )
        ctx.contentResolver.notifyChange(recentsUri, null)
    }

    private fun notifyParentAndRecentsChanged(resolvedPath: String) {
        context?.let { ctx ->
            val parentPath = File(resolvedPath).parent ?: HOME_DIR
            notifyChildDocumentsChange(ctx, parentPath)
        }
    }

    private fun <T> runBlockingWithSignal(
        signal: CancellationSignal?,
        timeoutMs: Long,
        block: suspend CoroutineScope.() -> T,
    ): T {
        signal?.throwIfCanceled()
        return runBlocking {
            val currentJob = coroutineContext[Job]!!
            signal?.setOnCancelListener {
                currentJob.cancel(CancellationException("Query cancelled by signal"))
            }
            // Note: We explicitly catch only TimeoutCancellationException to translate query
            // timeouts into FileNotFoundException (the framework-expected error for
            // DocumentsProvider).
            // Any other CancellationException (e.g., from signal cancellation) is allowed to
            // propagate so callers can translate it into OperationCanceledException.
            try {
                withTimeout(timeoutMs) { block() }
            } catch (e: TimeoutCancellationException) {
                throw FileNotFoundException("Timeout executing query")
            } finally {
                signal?.setOnCancelListener(null)
            }
        }
    }

    private fun removeWriteSession(resolvedPath: String, session: WriteSession) {
        activeWriteSessions.compute(resolvedPath) { _, list ->
            list?.apply { remove(session) }?.takeIf { it.isNotEmpty() }
        }
    }

    companion object {
        private const val TAG = "GuestDocumentsProvider"
        private const val ROOT_ID = "guest_root"
        private const val ROOT_DOCUMENT_ID = "root"
        private const val HOME_DIR = GuestPathSanitizer.GUEST_HOME_DIR
        private const val WRITE_COMPLETION_WAIT_TIMEOUT_MS = 15_000L
        private const val DELETE_COMPLETION_WAIT_TIMEOUT_MS = 2_000L
        private const val QUERY_SEARCH_TIMEOUT_MS = 5_000L
        private const val DEFAULT_SEARCH_DOCUMENTS_LIMIT = 50
        private const val SHARED_TMP_DIR_NAME = "shared_tmp"
        private const val WRITE_TMP_FILE_PREFIX = "write_"
        private const val READ_TMP_FILE_PREFIX = "read_"
        private const val TMP_FILE_SUFFIX = ".tmp"
        private const val MILLIS_PER_SECOND = 1000L
        private const val DEFAULT_RECENT_DOCUMENTS_LIMIT = 64
        private const val QUERY_RECENTS_TIMEOUT_MS = 5_000L

        private fun getSftpClient(): SftpClient? = VmController.getSftpClient()

        private val DEFAULT_ROOT_PROJECTION =
            arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_TITLE,
                DocumentsContract.Root.COLUMN_FLAGS,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_ICON,
            )

        private val DEFAULT_DOCUMENT_PROJECTION =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
    }
}
