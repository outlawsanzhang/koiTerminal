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
package com.android.virtualization.koiterminal.new2.core

import android.net.Uri
import android.os.Process
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Parameters for copying a file to the VM before executing a command. */
data class CopyAndRunParams(
    val sourceUri: Uri,
    val relativeDestinationPath: String,
    val callingUid: Int = Process.INVALID_UID,
)

/**
 * Represents a command pending execution in a terminal session.
 *
 * @property command The shell command string to execute.
 * @property goBackground Whether the application should move to the background once the command is
 *   executed.
 * @property copyAndRunParams Optional parameters for copying a file to the VM before executing the
 *   command.
 */
data class PendingCommand(
    val command: String,
    val goBackground: Boolean = false,
    val copyAndRunParams: CopyAndRunParams? = null,
)

/**
 * Single source of truth for terminal sessions. Manages the list of active sessions and the
 * currently selected session.
 */
object TerminalSessionRepository {
    private val _sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    val sessions: StateFlow<List<TerminalSession>> = _sessions.asStateFlow()

    private val _windowTabCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val _pendingCommands = MutableStateFlow<Map<String, PendingCommand>>(emptyMap())
    val pendingCommands: StateFlow<Map<String, PendingCommand>> = _pendingCommands.asStateFlow()

    fun setPendingCommand(tabId: String, pending: PendingCommand) {
        val current = _pendingCommands.value.toMutableMap()
        current[tabId] = pending
        _pendingCommands.value = current
    }

    fun clearPendingCommand(tabId: String) {
        val current = _pendingCommands.value.toMutableMap()
        current.remove(tabId)
        _pendingCommands.value = current
    }

    fun updateTabCount(windowId: String, count: Int) {
        Log.d("TerminalSessionRepo", "updateTabCount: windowId=$windowId, count=$count")
        val current = _windowTabCounts.value.toMutableMap()
        if (count > 0) {
            current[windowId] = count
        } else {
            current.remove(windowId)
        }
        _windowTabCounts.value = current
    }

    fun totalTabCount(): Int {
        return _windowTabCounts.value.values.sum()
    }

    /** Adds a new terminal session for a window and returns its ID. */
    fun addSession(windowId: String): String {
        val newSession = TerminalSession(windowId = windowId)
        Log.d("TerminalSessionRepo", "addSession: windowId=$windowId, sessionId=${newSession.id}")
        val currentList = _sessions.value.toMutableList()
        currentList.add(newSession)
        _sessions.value = currentList
        return newSession.id
    }

    /** Removes a session by ID. */
    fun removeSession(id: String) {
        Log.d("TerminalSessionRepo", "removeSession: id=$id")
        val currentList = _sessions.value.toMutableList()
        val index = currentList.indexOfFirst { it.id == id }
        if (index == -1) return

        currentList.removeAt(index)
        _sessions.value = currentList
    }

    /** Removes all sessions associated with a window. */
    fun removeSessionsForWindow(windowId: String) {
        Log.d("TerminalSessionRepo", "removeSessionsForWindow: windowId=$windowId")
        val currentList = _sessions.value.toMutableList()
        currentList.removeAll { it.windowId == windowId }
        _sessions.value = currentList
    }

    /** Resets the sessions to a single new session for a specific window. */
    fun reset(windowId: String) {
        Log.d("TerminalSessionRepo", "reset: windowId=$windowId")
        val newSession = TerminalSession(windowId = windowId)
        val currentList = _sessions.value.toMutableList()
        currentList.removeAll { it.windowId == windowId }
        currentList.add(newSession)
        _sessions.value = currentList
    }

    private val approvedTokens = mutableSetOf<String>()

    fun generateAndRegisterToken(): String {
        val token = UUID.randomUUID().toString()
        approvedTokens.add(token)
        return token
    }

    fun consumeToken(token: String?): Boolean {
        if (token == null) return false
        return approvedTokens.remove(token)
    }
}
