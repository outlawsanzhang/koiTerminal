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
package com.android.virtualization.koiterminal.new2.core

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import com.android.virtualization.koiterminal.R
import java.io.File
import java.io.IOException

object SafUriResolver {
    private const val PREFS_NAME = "terminal_settings"
    private const val KEY_SHARED_FOLDERS = "shared_folders_uris"
    private const val EXTERNAL_STORAGE_PROVIDER_AUTHORITY = "com.android.externalstorage.documents"
    private const val DOWNLOADS_PROVIDER_AUTHORITY = "com.android.providers.downloads.documents"

    /**
     * Resolves a Storage Access Framework Tree Uri to an absolute local path. Returns null if the
     * Uri cannot be resolved or is not supported.
     */
    private fun resolveSecureChildPath(baseDir: File, relativePath: String): String? {
        try {
            val canonicalBase = baseDir.canonicalPath
            val canonicalChild = File(baseDir, relativePath).canonicalPath
            if (
                canonicalChild == canonicalBase ||
                    canonicalChild.startsWith(canonicalBase + File.separator)
            ) {
                return canonicalChild
            }
        } catch (e: IOException) {
            // Ignore
        }
        return null
    }

    fun resolveUriToPath(context: Context, uri: Uri): String? {
        try {
            if (DocumentsContract.isTreeUri(uri)) {
                val authority = uri.authority
                if (
                    authority != EXTERNAL_STORAGE_PROVIDER_AUTHORITY &&
                        authority != DOWNLOADS_PROVIDER_AUTHORITY
                ) {
                    return null
                }
                val treeId = DocumentsContract.getTreeDocumentId(uri) ?: return null
                val colonIndex = treeId.indexOf(':')
                if (colonIndex == -1) return null
                val type = treeId.substring(0, colonIndex)
                val relativePath = treeId.substring(colonIndex + 1)

                if ("primary".equals(type, ignoreCase = true)) {
                    val baseDir = Environment.getExternalStorageDirectory()
                    return resolveSecureChildPath(baseDir, relativePath)
                } else if ("downloads".equals(type, ignoreCase = true)) {
                    val baseDir =
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        )
                    return resolveSecureChildPath(baseDir, relativePath)
                } else {
                    // Secondary external storage (SD cards, USB drives, etc.)
                    val storageManager = context.getSystemService(StorageManager::class.java)
                    val volumes = storageManager.storageVolumes
                    for (volume in volumes) {
                        val uuid = volume.uuid
                        if (uuid != null && uuid.equals(type, ignoreCase = true)) {
                            val volumeDir = volume.directory
                            if (volumeDir != null) {
                                return resolveSecureChildPath(volumeDir, relativePath)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // Fallback / ignore any parsing exceptions
        }
        return null
    }

    fun resolveUriToPathWithFallback(context: Context, uri: Uri): String {
        return resolveUriToPath(context, uri) ?: uri.path ?: uri.toString()
    }

    fun getSharedFolders(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_SHARED_FOLDERS, emptySet()) ?: emptySet()
    }

    fun addSharedFolder(context: Context, uriString: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val folders =
            prefs.getStringSet(KEY_SHARED_FOLDERS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (folders.add(uriString)) {
            prefs.edit().putStringSet(KEY_SHARED_FOLDERS, folders).apply()
        }
    }

    fun removeSharedFolder(context: Context, uriString: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val folders =
            prefs.getStringSet(KEY_SHARED_FOLDERS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (folders.remove(uriString)) {
            prefs.edit().putStringSet(KEY_SHARED_FOLDERS, folders).apply()
        }
    }

    fun getDisplayPath(context: Context, path: String): String {
        val extStoragePath = Environment.getExternalStorageDirectory().absolutePath
        if (path == extStoragePath) {
            return context.getString(R.string.internal_storage)
        }
        if (path.startsWith("$extStoragePath/")) {
            return path.substring(extStoragePath.length + 1)
        }
        return path
    }
}
