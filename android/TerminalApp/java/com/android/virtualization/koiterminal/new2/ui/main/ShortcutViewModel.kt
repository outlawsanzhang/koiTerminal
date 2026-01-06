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
package com.android.virtualization.koiterminal.new2.ui.main

import android.app.Application
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import com.android.virtualization.koiterminal.new2.core.KeyCombination
import com.android.virtualization.koiterminal.new2.core.ShortcutAction
import com.android.virtualization.koiterminal.new2.core.ShortcutManager
import com.android.virtualization.koiterminal.new2.core.ShortcutMode
import com.android.virtualization.koiterminal.new2.core.ShortcutScope

class ShortcutViewModel(application: Application) : AndroidViewModel(application) {
    private val manager = ShortcutManager.getInstance(application)

    val entries = manager.entries

    fun updateMode(action: ShortcutAction, mode: ShortcutMode) {
        manager.updateMode(action, mode)
    }

    fun updateCustomKey(action: ShortcutAction, keyCombination: KeyCombination) {
        manager.updateCustomKey(action, keyCombination)
    }

    fun checkCollision(targetKey: KeyCombination, excludeAction: ShortcutAction? = null) =
        manager.checkCollision(targetKey, excludeAction)

    fun overwriteKey(action: ShortcutAction, newKey: KeyCombination) {
        manager.overwriteKey(action, newKey)
    }

    fun match(event: KeyEvent, scope: ShortcutScope): ShortcutAction? {
        return manager.match(event, scope)
    }
}
