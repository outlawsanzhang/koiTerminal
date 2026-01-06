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

package com.android.virtualization.koiterminal.tests

import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.virtualization.koiterminal.DisplaySurfaceView
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DisplaySurfaceViewTest {
    private lateinit var displaySurfaceView: DisplaySurfaceView

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        displaySurfaceView = DisplaySurfaceView(context, null)
    }

    @Test
    fun testConvertAndroidKeyCodeToEvdevScanCode_modifiersAndNavigation() {
        // Shift keys
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_SHIFT_LEFT)
            )
            .isEqualTo(0x2A.toShort())
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(
                    KeyEvent.KEYCODE_SHIFT_RIGHT
                )
            )
            .isEqualTo(0x36.toShort())

        // Del keys
        assertThat(displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_DEL))
            .isEqualTo(0x0E.toShort())
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(
                    KeyEvent.KEYCODE_FORWARD_DEL
                )
            )
            .isEqualTo(0x6F.toShort())

        // Common keys
        assertThat(displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_TAB))
            .isEqualTo(0x0F.toShort())
        assertThat(displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_ESCAPE))
            .isEqualTo(0x01.toShort())
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_CTRL_LEFT)
            )
            .isEqualTo(0x1D.toShort())
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_ALT_LEFT)
            )
            .isEqualTo(0x38.toShort())
    }

    @Test
    fun testConvertAndroidKeyCodeToEvdevScanCode_unmappedKey() {
        assertThat(
                displaySurfaceView.convertAndroidKeyCodeToEvdevScanCode(KeyEvent.KEYCODE_UNKNOWN)
            )
            .isEqualTo((-1).toShort())
    }
}
