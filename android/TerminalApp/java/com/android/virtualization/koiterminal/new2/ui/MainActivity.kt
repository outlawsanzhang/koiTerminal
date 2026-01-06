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
package com.android.virtualization.koiterminal.new2.ui

import android.app.Activity
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.android.virtualization.koiterminal.new2.core.ShortcutHandler
import com.android.virtualization.koiterminal.new2.core.TerminalSessionRepository
import com.android.virtualization.koiterminal.new2.ui.main.MainViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure the app handles insets manually and the window background is black
        // to prevent white flashes during IME animations or layout jumps.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawableResource(android.R.color.black)

        setContent {
            val darkTheme = isSystemInDarkTheme()
            val context = LocalContext.current
            val colorScheme =
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            val view = LocalView.current

            MaterialTheme(colorScheme = colorScheme) {
                val viewModel: MainViewModel = viewModel()
                val isFullscreen by viewModel.isFullscreen.collectAsStateWithLifecycle()

                LaunchedEffect(isFullscreen) {
                    val window = (view.context as Activity).window
                    val insetsController =
                        WindowCompat.getInsetsController(window, window.decorView)
                    if (isFullscreen) {
                        insetsController.hide(WindowInsetsCompat.Type.systemBars())
                        insetsController.systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    } else {
                        insetsController.show(WindowInsetsCompat.Type.systemBars())
                        insetsController.isAppearanceLightStatusBars = !darkTheme
                    }
                }

                // Handle the initial intent that started the activity.
                // Wrapped in LaunchedEffect(Unit) to ensure it's only processed once
                // and not on every recomposition.
                LaunchedEffect(Unit) { viewModel.handleIntent(verifyAndEnrichIntent(intent)) }
                LaunchedEffect(viewModel) {
                    viewModel.closeWindow.collect { finishAndRemoveTask() }
                }
                LaunchedEffect(viewModel) {
                    viewModel.moveToBackground.collect { moveTaskToBack(true) }
                }
                MainScreen(viewModel)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        android.util.Log.d(
            "TerminalKeyDebug",
            "MainActivity.dispatchKeyEvent: keyCode=${event.keyCode}, action=${event.action}, ctrl=${event.isCtrlPressed}, shift=${event.isShiftPressed}",
        )
        if (ShortcutHandler.dispatch(this, event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val enriched = verifyAndEnrichIntent(intent)
        setIntent(enriched)
        val viewModel = androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java]
        viewModel.handleIntent(enriched)
    }

    override fun onResume() {
        super.onResume()
        val viewModel = androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java]
        viewModel.refreshPermissionState()
    }

    override fun onPause() {
        super.onPause()
        MediaScannerConnection.scanFile(
            this,
            arrayOf("/storage/emulated/${userId}/Download"),
            null /* mimeTypes */,
            null, /* callback */
        )
    }

    private fun verifyAndEnrichIntent(intent: Intent): Intent {
        val referrer = referrer
        if (referrer != null) {
            intent.putExtra(EXTRA_REFERRER_APP, referrer.toString())
        }

        // Note: MainActivity may be launched in a new task (e.g. via FLAG_ACTIVITY_NEW_TASK
        // or due to taskAffinity differences), which prevents getCallingActivity() from
        // returning a valid value. To bypass this Android platform limitation, we verify
        // the intent's validity using a one-time security token issued by TerminalIntentActivity.
        val token = intent.getStringExtra(EXTRA_COMMAND_TOKEN)
        val isVerified = TerminalSessionRepository.consumeToken(token)

        if (!isVerified) {
            if (intent.hasExtra(TerminalIntentActivity.EXTRA_APPROVED_COMMAND)) {
                Log.w("MainActivity", "Rejected unverified command intent (invalid/missing token)")
                intent.removeExtra(TerminalIntentActivity.EXTRA_APPROVED_COMMAND)
                intent.removeExtra(TerminalIntentActivity.EXTRA_GO_BACKGROUND)
                intent.removeExtra(TerminalIntentActivity.EXTRA_DESTINATION_PATH)
                intent.removeExtra(TerminalIntentActivity.EXTRA_CALLING_UID)
                intent.clipData = null
            }
        } else {
            Log.d("MainActivity", "Successfully verified command intent via security token")
            intent.removeExtra(EXTRA_COMMAND_TOKEN)
        }
        return intent
    }

    companion object {
        // For now, let's keep actions listed in the AndroidManifest.xml as is, and just rename the rest to koiterminal
        // <action android:name="com.android.virtualization.terminal.action.SHARE_DIRECTORY" />
        const val ACTION_NEW_WINDOW = "android.virtualization.koiterminal.action.NEW_WINDOW"
        const val ACTION_OPEN_SETTINGS = "android.virtualization.koiterminal.action.OPEN_SETTINGS"
        const val ACTION_OPEN_SETTINGS_PORT =
            "android.virtualization.koiterminal.action.OPEN_SETTINGS_PORT"
        const val ACTION_OPEN_SETTINGS_KEEP_AWAKE =
            "android.virtualization.koiterminal.action.OPEN_SETTINGS_KEEP_AWAKE"
        const val ACTION_PROMPT_GLOBAL_PORT_FORWARDING =
            "android.virtualization.koiterminal.action.PROMPT_GLOBAL_PORT_FORWARDING"
        const val ACTION_PROMPT_URL_FORWARDING =
            "android.virtualization.koiterminal.action.PROMPT_URL_FORWARDING"
        const val EXTRA_CONFIG_PATH = "com.android.virtualization.koiterminal.EXTRA_CONFIG_PATH"
        const val EXTRA_REFERRER_APP = "com.android.virtualization.koiterminal.EXTRA_REFERRER_APP"
        const val EXTRA_COMMAND_TOKEN = "com.android.virtualization.koiterminal.EXTRA_COMMAND_TOKEN"
    }
}

/**
 * Configures the system caption bar visual appearance for freeform multi-window mode. Ensures
 * window navigation controls (minimize, maximize, close) render with appropriate dark or light
 * contrasts against the background title bar layer.
 */
internal fun WindowInsetsController.setCaptionBarAppearance(isLight: Boolean) {
    val transparentBackground = WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND
    val lightCaptionBars = WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS
    val appearance = transparentBackground or (if (isLight) lightCaptionBars else 0)
    val mask = transparentBackground or lightCaptionBars
    setSystemBarsAppearance(appearance, mask)
}
