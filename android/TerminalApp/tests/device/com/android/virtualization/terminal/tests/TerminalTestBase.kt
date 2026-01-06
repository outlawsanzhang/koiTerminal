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

import android.app.Instrumentation
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToLog
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.IdlingPolicies
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import androidx.work.testing.WorkManagerTestInitHelper
import com.android.virtualization.koiterminal.R
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.TimeUnit
import org.junit.Rule

private const val TAG = "TerminalTestHelper"

const val PACKAGE_NAME = "com.android.virtualization.koiterminal"
const val SHELL_PROMPT = "droid@debian: ~"

abstract class TerminalTestBase {
    @get:Rule val rule = createEmptyComposeRule()

    private fun scaledTimeout(baseMs: Long): Long {
        val isVirtualDevice = Build.DEVICE.startsWith("vsoc_") || Build.DEVICE.startsWith("emu")
        return baseMs * if (isVirtualDevice) 4 else 1
    }

    val INSTALL_TIMEOUT_MS: Long = scaledTimeout(TimeUnit.MINUTES.toMillis(10))
    val BOOT_TIMEOUT_MS: Long = scaledTimeout(TimeUnit.MINUTES.toMillis(5))
    val UI_UPDATE_TIMEOUT_MS: Long = scaledTimeout(TimeUnit.MINUTES.toMillis(1))
    val CHECK_INTERVAL_MS: Long = scaledTimeout(TimeUnit.SECONDS.toMillis(5))

    lateinit var instrumentation: Instrumentation
    lateinit var context: Context
    lateinit var device: UiDevice
    var activityManager: ActivityManager? = null

    @Throws(Exception::class)
    open fun setup() {
        instrumentation = InstrumentationRegistry.getInstrumentation()
        context = instrumentation.getTargetContext()
        device = UiDevice.getInstance(instrumentation)!!

        // Timeout for UI to become IDLE to make espresso/compose UI testing framework happy
        IdlingPolicies.setMasterPolicyTimeout(3, TimeUnit.MINUTES)
        IdlingPolicies.setIdlingResourceTimeout(3, TimeUnit.MINUTES)

        // Manually initialize work manager to prevent runtime crash
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    fun startInstall(upgrade: Boolean = false) {
        val buttonResId =
            if (upgrade) R.string.upgrade_btn_upgrade else R.string.installer_btn_install
        val buttonText = activityManager!!.activity.getString(buttonResId)
        val installBtnNode = rule.onNode(hasText(buttonText) and hasRole(Role.Button))
        val waitStartTime = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - waitStartTime < UI_UPDATE_TIMEOUT_MS) {
            try {
                installBtnNode.performClick()
                return
            } catch (e: AssertionError) {
                Log.w(TAG, "Installation/upgrade button hasn't been shown, yet", e)
            }
            SystemClock.sleep(CHECK_INTERVAL_MS)
        }
        assertWithMessage("Install/upgrade button not found or not clickable").fail()
    }

    fun takeScreenshot(tag: String) {
        // Sync this with AndroidTest.xml
        val dir = Environment.getExternalStoragePublicDirectory("ferrochrome_screenshots")
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())
        val fileName = "screenshot-$timestamp-$tag.png"
        val file = File(dir, fileName)
        file.parentFile?.mkdirs()
        assertThat(device.takeScreenshot(file)).isTrue()
    }

    // This only works well on IDLE state because infinite boot progress bar would
    // cause runtime crash. See: b/502561836 for detail.
    fun getAppState(): AppState {
        if (PACKAGE_NAME != device.currentPackageName) {
            return AppState.NeedLaunch
        }

        assertThat(activityManager).isNotNull()
        val activity = activityManager!!.activity

        val installBtnText = activity.getString(R.string.installer_btn_install)
        val upgradeBtnText = activity.getString(R.string.upgrade_btn_upgrade)
        val cancelBtnText = activity.getString(R.string.installer_btn_cancel)
        val connectingText = activity.getString(R.string.terminal_message_connecting)

        val installBtnNode = rule.onAllNodesWithText(installBtnText)
        val upgradeBtnNode = rule.onAllNodesWithText(upgradeBtnText)
        val cancelBtnNode = rule.onAllNodesWithText(cancelBtnText)
        val progressBarNode = rule.onAllNodesWithTag("ProgressIndicator")
        val connectingTextNode = rule.onAllNodesWithText(connectingText)
        val terminalNode = device.findObject(UiSelector().text(SHELL_PROMPT))

        // Note: Can't use onWebView() because ttyd renders with unreadable <canvas>.
        // TODO: Replace this to read from ttyd. This currently reads tab title.
        if (terminalNode.exists()) {
            return AppState.Ready
        }

        try {
            onView(isAssignableFrom(WebView::class.java)).check(matches(isDisplayed()))
            return AppState.Connected
        } catch (e: Exception) {
            // no-op
        }

        connectingTextNode.fetchSingleSemanticsNode()?.let {
            return AppState.Connecting
        }

        // Progress bar means either installing or booting
        val progress =
            progressBarNode.fetchSingleSemanticsNode()?.let {
                it.config.getOrElseNullable(SemanticsProperties.ProgressBarRangeInfo, { null })
            }
        if (progress == ProgressBarRangeInfo.Indeterminate) {
            return AppState.Booting
        } else if (progress != null) {
            return AppState.Installing(progress.current, progress.range.endInclusive)
        }

        cancelBtnNode.fetchSingleSemanticsNode()?.let {
            // Cancel button exists, but installation progress bar wasn't available just before.
            // Perhaps installation is started in the middle.
            return AppState.Installing(0f, 0f)
        }
        if (installBtnNode.fetchSingleSemanticsNode() != null) {
            return AppState.NeedInstall
        }
        if (upgradeBtnNode.fetchSingleSemanticsNode() != null) {
            return AppState.NeedUpgrade
        }

        Log.i(TAG, "Failed to detect app state. Dumping hierarchy and taking screenshot..")
        rule.onRoot(useUnmergedTree = true).printToLog(TAG)
        takeScreenshot("unidentified-state")

        return AppState.Unidentified
    }

    // TODO: Test notification. UiDevice supports it, but then it needs manual swipe for reading
    // text.
    fun ensureReady(timeoutMs: Long, mayInstall: Boolean) {
        val startTime = SystemClock.elapsedRealtime()
        var lastAppState: AppState = AppState.NeedLaunch

        // TODO(b/502561836): Remove this workaround when CircularProgressIndicator() no longer
        // crashes
        rule.mainClock.autoAdvance = false
        try {
            while (SystemClock.elapsedRealtime() - startTime < timeoutMs) {
                run loop@{
                    val appState = getAppState()
                    when (appState) {
                        is AppState.NeedLaunch -> {
                            activityManager = ActivityManager.launchActivity(context)
                        }
                        is AppState.NeedInstall -> startInstall()
                        is AppState.NeedUpgrade -> startInstall(upgrade = true)
                        is AppState.Installing -> {
                            if (
                                lastAppState is AppState.Installing &&
                                    appState.max == lastAppState.max
                            ) {
                                assertThat(appState.progress).isAtLeast(lastAppState.progress)
                            }
                        }
                        is AppState.Ready -> return
                        is AppState.Unidentified -> return@loop
                        else -> {
                            /* pass-through */
                        }
                    }

                    if (!mayInstall) {
                        assertThat(appState.ord).isAtLeast(AppState.Booting.ord)
                    }

                    assertThat(appState.ord).isAtLeast(lastAppState.ord)
                    if (lastAppState.ord != appState.ord) {
                        Log.d(TAG, "App state has changed $lastAppState -> $appState")
                    }
                    lastAppState = appState
                }
                SystemClock.sleep(CHECK_INTERVAL_MS)
                rule.mainClock.advanceTimeBy(CHECK_INTERVAL_MS)
            }
            takeScreenshot("boot-failed")
            assertWithMessage("Failed to boot within timeout").fail()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }
}

fun hasRole(role: Role): SemanticsMatcher =
    SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

// Custom fetchSemanticsNode() that does not throw exception when node is missing
fun SemanticsNodeInteractionCollection.fetchSingleSemanticsNode(): SemanticsNode? {
    val nodes = this.fetchSemanticsNodes()
    if (nodes.isEmpty()) {
        return null
    }

    assertThat(nodes).hasSize(1)
    return nodes.get(0)
}
