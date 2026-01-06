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

package com.android.virtualization.koiterminal

import android.os.SystemProperties

public object Constants {
    const val TAG: String = "VmTerminalApp"
    const val PREFIX: String = "com.android.virtualization.koiterminal."
    const val GUEST_DOCUMENTS_PROVIDER_AUTHORITY: String = "${PREFIX}guestdocuments"

    val IS_EMULATOR: Boolean =
        {
            val deviceName = SystemProperties.get("ro.product.vendor.device", "")
            val cuttlefish = deviceName.startsWith("vsoc_")
            val goldfish = deviceName.startsWith("emu64")

            cuttlefish || goldfish
        }()

    fun adjustTimeout(timeout: Long): Long {
        return timeout * (if (IS_EMULATOR) 10 else 1)
    }
}
