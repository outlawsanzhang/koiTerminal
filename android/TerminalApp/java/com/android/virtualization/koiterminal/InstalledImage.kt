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
import android.os.FileUtils
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import androidx.annotation.VisibleForTesting
import com.android.virtualization.koiterminal.Constants.TAG
import com.google.gson.GsonBuilder
import com.google.gson.InstanceCreator
import java.io.BufferedReader
import java.io.FileReader
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.io.path.readText
import kotlin.math.ceil

/** Collection of files that consist of a VM image. */
public class InstalledImage private constructor(val installDir: Path) {
    private val rootPartition: Path = installDir.resolve(ROOTFS_FILENAME)
    val backupFile: Path = installDir.resolve(BACKUP_FILENAME)

    /** The path to the VM config file. */
    val configPath: Path = installDir.resolve(CONFIG_FILENAME)
    private val marker: Path = installDir.resolve(MARKER_FILENAME)
    private val cidataBuildIdPath: Path = installDir.resolve(CIDATA_BUILD_ID_FILENAME)

    data class BuildInfo(
        val rawString: String,
        val target: String, // "ferrochrome/aarch64/hourly"
        val buildId: Int, // 5106
        val timestamp: ZonedDateTime,
    ) {
        companion object {
            // Regex captures: Group 1 (Target), Group 2 (ID), Group 3 (Date)
            // This handles cases where the target itself might contain hyphens.
            private val PATTERN = """^(.*?)-(\d+)-(.*)$""".toRegex()
            private val PATTERN_CUSTOM = """^(\d+) (\d+)$""".toRegex()

            // Matches: "Fri Nov 28 04:09:48 UTC 2025"
            private val DATE_FORMATTER =
                DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss z yyyy", Locale.US)

            fun parse(input: String): BuildInfo {
                val match = PATTERN.find(input)
                if (match == null) {
                    // For outdated custom images
                    val match = PATTERN_CUSTOM.find(input)
                        ?: throw IllegalArgumentException(
                            "String does not match 'target-id-date' format: $input"
                        )
                    val (version, yearStr) = match.destructured
                    val year = yearStr.toInt()
                    return BuildInfo(
                        rawString = input,
                        target = "koi/aarch64/$version",
                        buildId = year,
                        timestamp = ZonedDateTime.parse("Fri Nov 28 04:09:48 UTC 2025", DATE_FORMATTER).withYear(year),
                    )
                }

                val (target, idStr, dateStr) = match.destructured

                return BuildInfo(
                    rawString = input,
                    target = target,
                    buildId = idStr.toInt(),
                    timestamp = ZonedDateTime.parse(dateStr, DATE_FORMATTER),
                )
            }
        }
    }

    data class KoiConfigBase(
        val version: Int = 0,
        @Transient
        val timestamp: Long = 0,
    )

    data class KoiConfigVmV1(
    )

    data class KoiConfigV1(
        val version: Int = 0,
        @Transient
        val timestamp: Long = 0,
        @Transient
        val active: Int = 0,
        val machines: List<KoiConfigVmV1> = listOf(),
    ) {
        val activeMachine: KoiConfigVmV1?
            get() = machines.get(active)

        /// Returns null if index is invalid
        fun editMachine(index: Int?, map: (KoiConfigVmV1) -> KoiConfigVmV1): KoiConfigV1? {
            val index = index ?: active
            machines.get(index)?.let {
                // Keep everything but the one at [idx], change its value
                val machines = machines.mapIndexed { idx, value ->
                    if (idx == index) map(value)
                    else value
                }
                return this.copy(machines = machines)
            }
            return null
        }

        fun saveTo(configPath: Path) {
            Files.write(configPath, gson.toJson(this).toByteArray())
        }

        companion object {
            private val gson = GsonBuilder()
                .setPrettyPrinting()
                // .registerTypeAdapter(KoiConfigV1::class.java, InstanceCreator)
                .create()

            fun readFromPath(configPath: Path): KoiConfigV1 {
                val parsed = try {
                    val content = Files.readAllBytes(configPath).decodeToString()
                    val base = gson.fromJson(content, KoiConfigBase::class.java)
                    when (base.version) {
                        1 -> gson.fromJson(content, KoiConfigV1::class.java)
                        else -> throw IllegalArgumentException("koi_config.json version unrecognized: ${base.version}")
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Failed to load $configPath", e)
                    throw e
                }
                // Invalidation checks
                if (parsed == null) {
                    throw IllegalArgumentException("koi_config.json parsing returns null")
                }
                if (parsed.machines.size == 0) {
                    throw IllegalArgumentException("koi_config.json defines no machine")
                }
                // Passed checks. update modify time
                return parsed.copy(timestamp = Files.getLastModifiedTime(configPath).toMillis())
            }

            fun getDefault(): KoiConfigV1 {
                return KoiConfigV1(
                    version = 1,
                    timestamp = 0,
                    active = 0,
                    machines = listOf(
                        KoiConfigVmV1(
                        )
                    ),
                )
            }
        }
    }

    /** The build info of the installed image */
    val buildInfo: BuildInfo? by lazy { readBuildInfo() }

    var cidataBuildId: String? = null
        get() {
            field = field ?: readCidataBuildId()
            return field
        }
        private set

    var _koiConfig: KoiConfigV1? = null
    var koiConfig: KoiConfigV1
        get() {
            val configPath: Path = installDir.resolve(KOI_CONFIG_FILENAME)
            val result = if (!Files.exists(configPath)) {
                KoiConfigV1.getDefault()
            } else {
                val mtime = try {
                    Files.getLastModifiedTime(configPath).toMillis()
                } catch (e: Exception) {
                    0
                }
                val _koiConfigNow = _koiConfig
                if (_koiConfigNow != null && _koiConfigNow.timestamp >= mtime) {
                    return _koiConfigNow
                }
                KoiConfigV1.readFromPath(configPath)
            }
            _koiConfig = result
            return result
        }
        private set(value) {
            if (value == null) return
            val configPath: Path = installDir.resolve(KOI_CONFIG_FILENAME)
            value.saveTo(configPath)
            _koiConfig = value.copy(timestamp = Files.getLastModifiedTime(configPath).toMillis())
        }

    /** Tests if this InstalledImage is actually installed. */
    @VisibleForTesting
    public fun isInstalled(): Boolean {
        return Files.exists(marker)
    }

    fun isAidlGuestAgent(): Boolean {
        return !cidataBuildId.isNullOrEmpty()
    }

    /** Fully uninstall this InstalledImage by deleting everything. */
    @Throws(IOException::class)
    fun uninstallFully() {
        cidataBuildId = null
        // Deleting marker first to ensure that the next installation check
        // is guaranteed to return 'not installed'.
        Files.delete(marker)
        FileUtils.deleteContentsAndDir(installDir.toFile())
    }

    private fun readBuildInfo(): BuildInfo? {
        val file = installDir.resolve(BUILD_ID_FILENAME)
        if (!Files.exists(file)) {
            return null
        }
        try {
            BufferedReader(FileReader(file.toFile())).use { r ->
                return BuildInfo.parse(r.readLine())
            }
        } catch (e: IOException) {
            throw RuntimeException("Failed to read build ID", e)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Failed to parse build ID", e)
            return null
        }
    }

    private fun readCidataBuildId(): String {
        try {
            return cidataBuildIdPath.readText()
        } catch (e: IOException) {
            Log.d(
                TAG,
                "Failed to read CIDATA build id. Maybe guest agent over gRPC. err=" + e.toString(),
            )
            return ""
        }
    }

    fun isCompatible(context: Context): Boolean {
        if (Files.exists(java.nio.file.Paths.get("/sdcard/linux/force_upgrade"))) {
            Log.d(TAG, "isCompatible = false: Terminal image would be forcefully upgraded")
            return false
        }
        Log.d(TAG, "isCompatible: buildInfo=$buildInfo cidataBuildId=<$cidataBuildId>")
        val info = buildInfo ?: return false
        if (info.timestamp.year < RELEASE_YEAR) {
            Log.d(TAG, "isCompatible = false: Base image is outdated")
            return false
        }
        Log.d(TAG, "isCompatible = true, skipping cidata build ID verification")
        return true
    }

    @Throws(IOException::class)
    fun uninstallAndBackup(): Path {
        cidataBuildId = null
        Files.delete(marker)
        Files.move(rootPartition, backupFile, StandardCopyOption.REPLACE_EXISTING)
        return backupFile
    }

    fun hasBackup(): Boolean {
        return Files.exists(backupFile)
    }

    @Throws(IOException::class)
    fun deleteBackup() {
        Files.deleteIfExists(backupFile)
    }

    @Throws(IOException::class)
    fun getApparentSize(): Long {
        return Files.size(rootPartition)
    }

    @Throws(IOException::class)
    fun getPhysicalSize(): Long {
        val stat = RandomAccessFile(rootPartition.toFile(), "rw").use { raf -> Os.fstat(raf.fd) }
        // The unit of st_blocks is 512 byte in Android.
        return 512L * stat.st_blocks
    }

    @Throws(IOException::class)
    fun getSmallestSizePossible(): Long {
        runE2fsck(rootPartition)
        val p: String = rootPartition.toAbsolutePath().toString()
        val result = runCommand("/system/bin/resize2fs", "-P", p)
        val regex = "Estimated minimum size of the filesystem: ([0-9]+)".toRegex()
        val matchResult = result.lines().firstNotNullOfOrNull { regex.find(it) }
        if (matchResult != null) {
            try {
                val size = matchResult.groupValues[1].toLong()
                // The return value is the number of 4k block
                return roundUp(size * 4 * 1024)
            } catch (e: NumberFormatException) {
                // cannot happen
            }
        }
        val msg = "Failed to get min size, p=$p, result=$result"
        Log.e(TAG, msg)
        throw RuntimeException(msg)
    }

    @Throws(IOException::class)
    fun resize(desiredSize: Long): Long {
        val roundedUpDesiredSize = roundUp(desiredSize)
        val curSize = getApparentSize()

        runE2fsck(rootPartition)

        if (roundedUpDesiredSize == curSize) {
            return roundedUpDesiredSize
        }

        if (roundedUpDesiredSize > curSize) {
            if (!allocateSpace(roundedUpDesiredSize)) {
                return curSize
            }
        }
        resizeFilesystem(rootPartition, roundedUpDesiredSize)
        return getApparentSize()
    }

    @Throws(IOException::class)
    private fun allocateSpace(sizeInBytes: Long): Boolean {
        val curSizeInBytes = getApparentSize()
        try {
            RandomAccessFile(rootPartition.toFile(), "rw").use { raf ->
                Os.posix_fallocate(raf.fd, 0, sizeInBytes)
            }
            Log.d(TAG, "Allocated space to: $sizeInBytes bytes")
            return true
        } catch (e: ErrnoException) {
            Log.e(TAG, "Failed to allocate space", e)
            if (e.errno == OsConstants.ENOSPC) {
                Log.d(TAG, "Trying to truncate disk into the original size")
                truncate(curSizeInBytes)
                return false
            } else {
                throw IOException("Failed to allocate space", e)
            }
        }
    }

    @Throws(IOException::class)
    fun shrinkToMinimumSize(): Long {
        // Fix filesystem before resizing.
        runE2fsck(rootPartition)

        val p: String = rootPartition.toAbsolutePath().toString()
        runCommand("/system/bin/resize2fs", "-M", p)
        Log.d(TAG, "resize2fs -M completed: $rootPartition")

        // resize2fs may result in an inconsistent filesystem state. Fix with e2fsck.
        runE2fsck(rootPartition)
        return getApparentSize()
    }

    @Throws(IOException::class)
    fun truncate(size: Long) {
        try {
            RandomAccessFile(rootPartition.toFile(), "rw").use { raf -> Os.ftruncate(raf.fd, size) }
            Log.d(TAG, "Truncated space to: $size bytes")
        } catch (e: ErrnoException) {
            Log.e(TAG, "Failed to truncate space", e)
            throw IOException("Failed to truncate space", e)
        }
    }

    companion object {
        private const val INSTALL_DIRNAME = "linux"
        private const val ROOTFS_FILENAME = "root_part"
        private const val BACKUP_FILENAME = "root_part_backup"
        private const val CONFIG_FILENAME = "vm_config.json"
        private const val BUILD_ID_FILENAME = "build_id"
        const val CIDATA_BUILD_ID_FILENAME = "cidata.build_id"
        const val MARKER_FILENAME: String = "completed"
        const val KOI_CONFIG_FILENAME: String = "koi_config.json"

        const val RESIZE_STEP_BYTES: Long = 4 shl 20 // 4 MiB
        const val RELEASE_YEAR: Int = 2025

        /** Returns InstalledImage for a given app context */
        fun getDefault(context: Context): InstalledImage {
            val installDir = context.getFilesDir().toPath().resolve(INSTALL_DIRNAME)
            return InstalledImage(installDir)
        }

        @Throws(IOException::class)
        private fun runE2fsck(path: Path) {
            val p: String = path.toAbsolutePath().toString()
            runCommand("/system/bin/e2fsck", "-y", "-f", p)
            Log.d(TAG, "e2fsck completed: $path")
        }

        @Throws(IOException::class)
        private fun resizeFilesystem(path: Path, sizeInBytes: Long) {
            val sizeInMB = sizeInBytes / (1024 * 1024)
            if (sizeInMB == 0L) {
                Log.e(TAG, "Invalid size: $sizeInBytes bytes")
                throw IllegalArgumentException("Size cannot be zero MB")
            }
            val sizeArg = sizeInMB.toString() + "M"
            val p: String = path.toAbsolutePath().toString()
            runCommand("/system/bin/resize2fs", p, sizeArg)
            Log.d(TAG, "resize2fs completed: $path, size: $sizeArg")
        }

        @Throws(IOException::class)
        private fun runCommand(vararg command: String): String {
            try {
                val process = ProcessBuilder(*command).redirectErrorStream(true).start()
                process.waitFor()
                val result = String(process.inputStream.readAllBytes())
                if (process.exitValue() != 0) {
                    Log.w(
                        TAG,
                        "Process returned with error, command=${listOf(*command).joinToString(" ")}," +
                            "exitValue=${process.exitValue()}, result=$result",
                    )
                }
                return result
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Command interrupted", e)
            }
        }

        internal fun roundUp(bytes: Long): Long {
            // Round up every diskSizeStep MB
            return ceil((bytes.toDouble()) / RESIZE_STEP_BYTES).toLong() * RESIZE_STEP_BYTES
        }
    }
}
