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
import android.content.SharedPreferences
import android.util.Log
import com.android.internal.annotations.GuardedBy
import java.util.HashSet

data class ActivePort(val port: Int, val comm: String)

/**
 * PortsStateManager is responsible for communicating with shared preferences and managing state of
 * ports.
 */
class PortsStateManager
private constructor(
    private val sharedPref: SharedPreferences,
    private val appPref: SharedPreferences,
) {
    private val lock = Any()

    @GuardedBy("lock") private val activePorts: MutableMap<Int, ActivePort> = hashMapOf()

    // Retained for backward compatibility with previously saved legacy port numbers.
    @GuardedBy("lock")
    private val enabledPorts: MutableSet<Int> =
        sharedPref
            .getAll()
            .entries
            .filterIsInstance<MutableMap.MutableEntry<String, Int>>()
            .filter { it.value and FLAG_ENABLED == FLAG_ENABLED }
            .map { it.key.toIntOrNull() }
            .filterNotNull()
            .toMutableSet()

    @GuardedBy("lock")
    private val transientEnabledAppPorts: MutableMap<String, MutableSet<Int>> = hashMapOf()

    @GuardedBy("lock")
    private val enabledApps: MutableSet<String> =
        appPref
            .getAll()
            .entries
            .filterIsInstance<MutableMap.MutableEntry<String, Int>>()
            .filter {
                it.value and FLAG_ENABLED == FLAG_ENABLED && it.key != KEY_ALWAYS_ALLOW_APP_COUNT
            }
            .map { it.key }
            .toMutableSet()

    @GuardedBy("lock")
    private var alwaysAllowAppCount: Int = appPref.getInt(KEY_ALWAYS_ALLOW_APP_COUNT, 0)

    @GuardedBy("lock") private val listeners: MutableSet<Listener> = hashSetOf()

    fun getActivePorts(): Set<Int> {
        synchronized(lock) {
            return HashSet<Int>(activePorts.keys)
        }
    }

    fun getActivePortInfo(port: Int): ActivePort? {
        synchronized(lock) {
            return activePorts[port]
        }
    }

    fun getEnabledPorts(): Set<Int> {
        synchronized(lock) {
            return HashSet<Int>(enabledPorts)
        }
    }

    fun getEnabledApps(): Set<String> {
        synchronized(lock) {
            return HashSet<String>(enabledApps)
        }
    }

    fun isPortAllowed(port: Int, comm: String): Boolean {
        synchronized(lock) {
            return enabledPorts.contains(port) ||
                enabledApps.contains(comm) ||
                transientEnabledAppPorts[comm]?.contains(port) == true
        }
    }

    fun updateActivePorts(ports: List<ActivePort>) {
        val oldPorts = getActivePorts()
        synchronized(lock) {
            activePorts.clear()
            activePorts.putAll(ports.associateBy { it.port })
        }
        notifyPortsStateUpdated(oldPorts, getActivePorts())
    }

    fun updateEnabledPort(port: Int, enabled: Boolean) {
        synchronized(lock) {
            val editor = sharedPref.edit()
            editor.putInt(port.toString(), if (enabled) FLAG_ENABLED else 0)
            editor.apply()
            if (enabled) {
                enabledPorts.add(port)
            } else {
                enabledPorts.remove(port)
                transientEnabledAppPorts.values.forEach { it.remove(port) }
                activePorts[port]?.comm?.let { comm ->
                    if (enabledApps.contains(comm)) {
                        updateEnabledAppLocked(comm, false)
                    }
                }
            }
        }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
    }

    fun enableTransientAppPorts(comm: String, ports: IntArray?) {
        if (comm.isEmpty() || ports == null) return
        synchronized(lock) {
            val set = transientEnabledAppPorts.getOrPut(comm) { hashSetOf() }
            ports.forEach { set.add(it) }
        }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
    }

    fun clearTransientAppPorts() {
        synchronized(lock) { transientEnabledAppPorts.clear() }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
    }

    // TODO(b/520179474): Migrate SharedPreferences to DataStore to prevent UI thread jank during
    // I/O.
    fun enablePersistedApp(comm: String): Int {
        if (comm.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            alwaysAllowAppCount++
            count = alwaysAllowAppCount

            val editor = appPref.edit()
            editor.putInt(comm, FLAG_ENABLED)
            editor.putInt(KEY_ALWAYS_ALLOW_APP_COUNT, count)
            editor.apply()

            enabledApps.add(comm)
        }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
        return count
    }

    fun updateEnabledApp(comm: String, enabled: Boolean) {
        if (comm.isEmpty()) return
        synchronized(lock) { updateEnabledAppLocked(comm, enabled) }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
    }

    private fun updateEnabledAppLocked(comm: String, enabled: Boolean) {
        val editor = appPref.edit()
        editor.putInt(comm, if (enabled) FLAG_ENABLED else 0)
        if (enabled) {
            enabledApps.add(comm)
        } else {
            if (enabledApps.remove(comm)) {
                alwaysAllowAppCount = maxOf(0, alwaysAllowAppCount - 1)
                editor.putInt(KEY_ALWAYS_ALLOW_APP_COUNT, alwaysAllowAppCount)
            }
            transientEnabledAppPorts.remove(comm)
        }
        editor.apply()
    }

    fun clearEnabledPorts() {
        synchronized(lock) {
            val editor = sharedPref.edit()
            editor.clear()
            editor.apply()
            enabledPorts.clear()
        }
        notifyPortsStateUpdated(getActivePorts(), getActivePorts())
    }

    fun registerListener(listener: Listener) {
        synchronized(lock) { listeners.add(listener) }
    }

    fun unregisterListener(listener: Listener) {
        synchronized(lock) { listeners.remove(listener) }
    }

    // TODO: it notifies when both enabledPort and activePort are changed, but doesn't provide
    // enabledPort's value change. Make this callback provide that information as well.
    private fun notifyPortsStateUpdated(oldActivePorts: Set<Int>, newActivePorts: Set<Int>) {
        synchronized(lock) { HashSet<Listener>(this@PortsStateManager.listeners) }
            .apply {
                Log.d("PortsStateManager", "PortsStateManager: broadcasting update notification to ${size} listeners")
            }
            .forEach {
                it.onPortsStateUpdated(HashSet<Int>(oldActivePorts), HashSet<Int>(newActivePorts))
            }
    }

    interface Listener {
        fun onPortsStateUpdated(oldActivePorts: Set<Int>, newActivePorts: Set<Int>) {}
    }

    companion object {
        private const val PREFS_NAME = ".PORTS"
        private const val PREFS_APP_NAME = ".PORTS_BY_APP"
        private const val KEY_ALWAYS_ALLOW_APP_COUNT = "always_allow_app_count"
        private const val FLAG_ENABLED = 1

        private var instance: PortsStateManager? = null

        @Synchronized
        fun getInstance(context: Context): PortsStateManager {
            if (instance == null) {
                val sharedPref =
                    context.getSharedPreferences(
                        context.getPackageName() + PREFS_NAME,
                        Context.MODE_PRIVATE,
                    )
                val appPref =
                    context.getSharedPreferences(
                        context.getPackageName() + PREFS_APP_NAME,
                        Context.MODE_PRIVATE,
                    )
                instance = PortsStateManager(sharedPref, appPref)
            }
            return instance!!
        }
    }
}
