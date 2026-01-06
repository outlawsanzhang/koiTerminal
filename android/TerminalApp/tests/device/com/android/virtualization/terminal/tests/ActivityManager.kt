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

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import com.android.virtualization.koiterminal.new2.ui.MainActivity

class ActivityManager(val scenario: ActivityScenario<MainActivity>, var activity: MainActivity) {
    companion object {
        fun launchActivity(context: Context): ActivityManager {
            val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)

            intent!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val scenario = ActivityScenario.launch<MainActivity>(intent!!)
            lateinit var activity: MainActivity
            scenario.onActivity { act -> activity = act }

            return ActivityManager(scenario, activity)
        }
    }
}
