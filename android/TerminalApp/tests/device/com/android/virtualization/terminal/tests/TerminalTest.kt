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

package com.android.virtualization.koiterminal.tests

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalTest : TerminalTestBase() {
    @Before
    @Throws(Exception::class)
    override fun setup() {
        super.setup()

        // App is either not-yet-started or already ready by previous setup()
        val appState = getAppState()
        when (appState) {
            is AppState.NeedLaunch,
            is AppState.NeedInstall,
            is AppState.NeedUpgrade -> {
                try {
                    ensureReady(INSTALL_TIMEOUT_MS, mayInstall = true)
                } catch (e: Exception) {
                    Log.e(TAG, "Exception when install and launch", e)
                    takeScreenshot("boot-failed")
                    throw e
                }
            }
            is AppState.Ready -> return
            else -> assertWithMessage("App is in weird state").fail()
        }
    }

    @Test
    fun boot() {
        // Nothing to do. The setup() ensures installation and boot.
    }

    companion object {
        const val TAG = "TerminalTest"
    }
}
