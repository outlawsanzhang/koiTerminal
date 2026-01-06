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
import android.content.SharedPreferences
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ShortcutManager(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _entries = MutableStateFlow<List<ShortcutEntry>>(emptyList())
    val entries: StateFlow<List<ShortcutEntry>> = _entries.asStateFlow()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        loadEntries()
    }

    init {
        loadEntries()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    private fun loadEntries() {
        val loaded =
            ShortcutAction.entries.map { action ->
                val modeStr =
                    prefs.getString(getKeyMode(action), ShortcutMode.DEFAULT.name)
                        ?: ShortcutMode.DEFAULT.name
                val mode = ShortcutMode.valueOf(modeStr)

                val customKey = loadCustomKey(action)
                ShortcutEntry(action, mode, customKey)
            }
        _entries.value = loaded
    }

    private fun getKeyMode(action: ShortcutAction): String = "mode_${action.name}"

    private fun getKeyCustom(action: ShortcutAction): String = "custom_${action.name}"

    private fun loadCustomKey(action: ShortcutAction): KeyCombination? {
        val serialized = prefs.getString(getKeyCustom(action), null) ?: return null
        return deserializeKey(serialized)
    }

    fun updateMode(action: ShortcutAction, mode: ShortcutMode) {
        prefs.edit().putString(getKeyMode(action), mode.name).apply()
    }

    fun forceReload() {
        loadEntries()
    }

    fun updateCustomKey(action: ShortcutAction, keyCombination: KeyCombination) {
        prefs
            .edit()
            .putString(getKeyCustom(action), serializeKey(keyCombination))
            .putString(getKeyMode(action), ShortcutMode.CUSTOM.name)
            .apply()
    }

    fun checkCollision(
        targetKey: KeyCombination,
        excludeAction: ShortcutAction? = null,
    ): List<ShortcutAction> {
        return _entries.value
            .filter { it.action != excludeAction }
            .filter { it.activeKey == targetKey }
            .map { it.action }
    }

    fun overwriteKey(action: ShortcutAction, newKey: KeyCombination) {
        // Find existing non-disabled collisions and disable them
        val collisions = checkCollision(newKey, excludeAction = action)
        val edit = prefs.edit()
        collisions.forEach { existingAction ->
            edit.putString(getKeyMode(existingAction), ShortcutMode.DISABLED.name)
        }
        // Update new action
        edit
            .putString(getKeyCustom(action), serializeKey(newKey))
            .putString(getKeyMode(action), ShortcutMode.CUSTOM.name)
            .apply()
    }

    fun match(event: KeyEvent, scope: ShortcutScope): ShortcutAction? {
        if (event.action != KeyEvent.ACTION_DOWN) return null
        val currentCombo = KeyCombination.fromKeyEvent(event)

        return _entries.value
            .filter { it.action.scope == scope }
            .firstOrNull { it.activeKey == currentCombo }
            ?.action
    }

    companion object {
        /**
         * Thread-Safe Singleton Architecture:
         * - Terminal views (instantiated in independent WindowContexts) and Settings UI
         *   (ApplicationContext) must sync the live shortcut entries seamlessly.
         * - A thread-safe volatile singleton ensures all background matching loops (JSBridge, IME)
         *   and UI threads reference an identical in-memory cache directly updated via
         *   PreferenceChangeListeners.
         */
        @Volatile private var instance: ShortcutManager? = null

        fun getInstance(context: Context): ShortcutManager {
            return instance
                ?: synchronized(this) {
                    instance ?: ShortcutManager(context.applicationContext).also { instance = it }
                }
        }

        private const val PREFS_NAME = "terminal_shortcuts"

        private fun serializeKey(key: KeyCombination): String {
            return "${key.keyCode},${key.ctrl},${key.shift},${key.alt}"
        }

        private fun deserializeKey(str: String): KeyCombination? {
            val parts = str.split(",")
            if (parts.size != 4) return null
            val keyCode = parts[0].toIntOrNull() ?: return null
            return KeyCombination(
                keyCode = keyCode,
                ctrl = parts[1].toBoolean(),
                shift = parts[2].toBoolean(),
                alt = parts[3].toBoolean(),
            )
        }

        val RESERVED_KEYS: Set<KeyCombination> =
            setOf(
                KeyCombination(KeyEvent.KEYCODE_C, ctrl = true),
                KeyCombination(KeyEvent.KEYCODE_D, ctrl = true),
                KeyCombination(KeyEvent.KEYCODE_Z, ctrl = true),
                KeyCombination(KeyEvent.KEYCODE_S, ctrl = true),
                KeyCombination(KeyEvent.KEYCODE_Q, ctrl = true),
                KeyCombination(KeyEvent.KEYCODE_L, ctrl = true),
            )

        fun isReservedKey(key: KeyCombination): Boolean {
            return RESERVED_KEYS.contains(key)
        }
    }
}
