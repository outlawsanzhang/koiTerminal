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
import android.hardware.usb.UsbDevice
import android.util.Log
import com.android.virtualization.koiterminal.R
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

class UsbDenylist(private val context: Context) {
    private val patterns = mutableListOf<DenylistPattern>()

    init {
        loadSystemAllowlists()
        loadAppDenylist()
    }

    fun isDenylisted(device: UsbDevice): Boolean {
        val matched = patterns.any { it.matches(device) }
        if (matched) {
            Log.i(
                TAG,
                "USB device denylisted: ${device.deviceName} (VID=${String.format("%04x", device.vendorId)}, PID=${String.format("%04x", device.productId)})",
            )
        }
        return matched
    }

    // Devices auto-allowed by the system should not be passed through to the VM
    // to prevent host system malfunction. We read system allowlists to deny them.
    private fun loadSystemAllowlists() {
        for (path in SYSTEM_ALLOWLIST_PATHS) {
            val file = File(path)
            if (!file.exists()) {
                Log.d(TAG, "System allowlist file not found: $path")
                continue
            }
            try {
                file.bufferedReader().use { reader -> parseSystemAllowlist(reader, path) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read system allowlist: $path", e)
            }
        }
    }

    private fun parseSystemAllowlist(reader: BufferedReader, path: String) {
        var lineCount = 0
        reader.forEachLine { line ->
            lineCount++
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                return@forEachLine
            }
            try {
                parseAndAddRule(trimmed)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse rule at $path:$lineCount: '$trimmed'", e)
            }
        }
    }

    // Rough parser for usbauthservice rules
    // Format: allow [device-attributes] [when system-conditions]
    // We only care about 'allow' rules with device-attributes (with-id, with-interface).
    private fun parseAndAddRule(rule: String) {
        val parts = rule.split(Regex("\\s+"))
        if (parts.isEmpty()) return
        if (parts[0] != "allow") return

        // We search for with-id or with-interface in the rule.
        // Since the rule can be complex, we use token scanning.
        var i = 1
        while (i < parts.size) {
            val part = parts[i]
            if (part == "when") {
                // Ignore system conditions
                break
            }
            if (part == "with-id") {
                if (i + 1 < parts.size) {
                    val next = parts[i + 1]
                    if (next == "any-of" || next == "one-of") {
                        val items = parseBracketedList(parts, i + 2)
                        for (item in items) {
                            parseDeviceId(item)?.let { patterns.add(it) }
                        }
                        i += 2 + items.size // Skip parsed parts (approximate)
                    } else {
                        parseDeviceId(next)?.let { patterns.add(it) }
                        i += 2
                    }
                } else {
                    i++
                }
            } else if (part == "with-interface") {
                if (i + 1 < parts.size) {
                    val next = parts[i + 1]
                    if (next == "any-of" || next == "one-of") {
                        val items = parseBracketedList(parts, i + 2)
                        for (item in items) {
                            parseInterface(item)?.let { patterns.add(it) }
                        }
                        i += 2 + items.size
                    } else {
                        parseInterface(next)?.let { patterns.add(it) }
                        i += 2
                    }
                } else {
                    i++
                }
            } else {
                i++
            }
        }
    }

    private fun parseBracketedList(parts: List<String>, startIndex: Int): List<String> {
        val list = mutableListOf<String>()
        if (startIndex >= parts.size || parts[startIndex] != "{") return list
        var i = startIndex + 1
        while (i < parts.size && parts[i] != "}") {
            val clean = parts[i].trim().removeSuffix(",")
            if (clean.isNotEmpty()) {
                list.add(clean)
            }
            i++
        }
        return list
    }

    // Format: vid:pid (e.g. 18d1:4ee7)
    // Wildcard '*' is supported.
    private fun parseDeviceId(token: String): DeviceIdPattern? {
        val parts = token.split(":")
        if (parts.size != 2) return null
        val vid = if (parts[0] == "*") null else parts[0].toIntOrNull(16)
        val pid = if (parts[1] == "*") null else parts[1].toIntOrNull(16)
        return DeviceIdPattern(vid, pid)
    }

    // Format: class:subclass:protocol (e.g. 03:*:*)
    // Wildcard '*' is supported.
    private fun parseInterface(token: String): InterfacePattern? {
        val parts = token.split(":")
        if (parts.size != 3) return null
        val cls = if (parts[0] == "*") return null else parts[0].toIntOrNull(16) ?: return null
        val subCls = if (parts[1] == "*") null else parts[1].toIntOrNull(16)
        val protocol = if (parts[2] == "*") null else parts[2].toIntOrNull(16)
        return InterfacePattern(cls, subCls, protocol)
    }

    private fun loadAppDenylist() {
        try {
            context.resources.openRawResource(R.raw.usb_denylist).use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    var lineCount = 0
                    reader.forEachLine { line ->
                        lineCount++
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                            return@forEachLine
                        }
                        parseDeviceId(trimmed)?.let { patterns.add(it) }
                            ?: Log.w(
                                TAG,
                                "Invalid App denylist entry at line $lineCount: '$trimmed'",
                            )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read App USB denylist resource", e)
        }
    }

    interface DenylistPattern {
        fun matches(device: UsbDevice): Boolean
    }

    data class DeviceIdPattern(val vid: Int?, val pid: Int?) : DenylistPattern {
        override fun matches(device: UsbDevice): Boolean {
            if (vid != null && device.vendorId != vid) return false
            if (pid != null && device.productId != pid) return false
            return true
        }
    }

    data class InterfacePattern(val cls: Int, val subCls: Int?, val protocol: Int?) :
        DenylistPattern {
        override fun matches(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass != cls) continue
                if (subCls != null && iface.interfaceSubclass != subCls) continue
                if (protocol != null && iface.interfaceProtocol != protocol) continue
                return true
            }
            return false
        }
    }

    companion object {
        private const val TAG = "UsbDenylist"
        private val SYSTEM_ALLOWLIST_PATHS =
            listOf("/system/etc/usb_auth/allowlist", "/vendor/etc/usb_auth/allowlist")
    }
}
