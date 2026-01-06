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

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.ui.MainActivity
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PortNotificationHelper(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
) {
    private val pendingNewPorts = mutableSetOf<OpenPort>()
    private var notificationJob: Job? = null
    private val nm = context.getSystemService(NotificationManager::class.java)

    fun onPortsChanged(currentPorts: List<OpenPort>, previousPorts: Set<Int>) {
        val currentPortSet = currentPorts.map { it.port }.toSet()
        val newPorts = currentPorts.filter { it.port !in previousPorts && !it.isForwarded }

        if (newPorts.isNotEmpty()) {
            val sharedPref =
                context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
            val autoForwardAll =
                sharedPref.getBoolean(SettingsViewModel.KEY_AUTO_FORWARD_ALL_PORTS, false)
            if (autoForwardAll) {
                newPorts.forEach { port -> VmController.enablePortForwarding(port.port, true) }
            } else {
                pendingNewPorts.addAll(newPorts)
                triggerNotificationDelayed()
            }
        }

        val closedPorts = previousPorts - currentPortSet
        closedPorts.forEach { portId ->
            pendingNewPorts.removeAll { it.port == portId }
            // TODO(b/517682047): Update combined notification content if only a subset of ports are
            // closed.
            nm.cancel(portId)
        }
        if (currentPortSet.isEmpty()) {
            nm.cancel(COMBINED_PORT_NOTIFICATION_ID)
        }
    }

    fun handleAutoForwardEnable(ports: IntArray?) {
        val sharedPref =
            context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        sharedPref.edit().putBoolean(SettingsViewModel.KEY_AUTO_FORWARD_ALL_PORTS, true).apply()

        // Show toast to notify user that auto-forward has been enabled globally,
        // reducing the risk of accidental activation.
        Toast.makeText(context, R.string.toast_auto_forward_enabled, Toast.LENGTH_SHORT).show()

        ports?.forEach { port ->
            VmController.enablePortForwarding(port, true)
            nm.cancel(port)
        }
        nm.cancel(COMBINED_PORT_NOTIFICATION_ID)
    }

    fun handlePortForwardMultiple(ports: IntArray?, enable: Boolean) {
        ports?.forEach { port ->
            VmController.enablePortForwarding(port, enable)
            nm.cancel(port)
        }
        nm.cancel(COMBINED_PORT_NOTIFICATION_ID)
    }

    private fun triggerNotificationDelayed() {
        if (notificationJob?.isActive == true) return

        notificationJob = coroutineScope.launch {
            delay(PORT_EVENT_BUFFER_DELAY_MS)

            val portsToNotify = pendingNewPorts.toList()
            pendingNewPorts.clear()

            if (portsToNotify.isNotEmpty()) {
                val sharedPref =
                    context.getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
                val autoForwardAll =
                    sharedPref.getBoolean(SettingsViewModel.KEY_AUTO_FORWARD_ALL_PORTS, false)

                if (autoForwardAll) {
                    portsToNotify.forEach { port ->
                        VmController.enablePortForwarding(port.port, true)
                    }
                } else {
                    showPortNotification(portsToNotify)
                }
            }
        }
    }

    private fun showPortNotification(ports: List<OpenPort>) {
        val groupedByApp = ports.groupBy { it.name }
        groupedByApp.forEach { (appName, appPorts) ->
            val comm = if (appName.isEmpty()) "unknown" else appName
            val notification = createAppPortNotification(comm, appPorts)
            val notifId = if (appPorts.isNotEmpty()) appPorts[0].port else comm.hashCode()
            nm.notify(notifId, notification)
        }
    }

    fun handleAppForwardTransient(comm: String, ports: IntArray?) {
        VmController.enableTransientAppPorts(comm, ports)
        ports?.forEach { nm.cancel(it) }
    }

    fun handleAppForwardPersisted(comm: String, ports: IntArray?) {
        val count = VmController.enablePersistedApp(comm)
        ports?.forEach { nm.cancel(it) }

        if (count >= 2) {
            val intent =
                Intent(context, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_PROMPT_GLOBAL_PORT_FORWARDING
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            try {
                PendingIntent.getActivity(
                        context,
                        0,
                        intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    )
                    .send()
            } catch (e: Exception) {
                context.startActivity(intent)
            }
        }
    }

    private fun createAppPortNotification(comm: String, ports: List<OpenPort>): Notification {
        val firstPort = if (ports.isNotEmpty()) ports[0].port else comm.hashCode()
        val pendingIntent = getPortSettingsPendingIntent(firstPort)

        val portNumbers = ports.map { it.port }.toIntArray()
        val portsString = ports.joinToString(", ") { "${it.port}" }

        val allowOnceIntent =
            Intent(context, VmService::class.java).apply {
                action = VmService.ACTION_PORT_FORWARD_APP_TRANSIENT
                putExtra(VmService.EXTRA_COMM, comm)
                putExtra(VmService.EXTRA_PORTS, portNumbers)
            }
        val allowOncePending =
            PendingIntent.getService(
                context,
                firstPort * 2,
                allowOnceIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val alwaysAllowAppIntent =
            Intent(context, VmService::class.java).apply {
                action = VmService.ACTION_PORT_FORWARD_APP_PERSISTED
                putExtra(VmService.EXTRA_COMM, comm)
                putExtra(VmService.EXTRA_PORTS, portNumbers)
            }
        val alwaysAllowAppPending =
            PendingIntent.getService(
                context,
                firstPort * 2 + 1,
                alwaysAllowAppIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val denyIntent =
            Intent(context, VmService::class.java).apply {
                action = VmService.ACTION_PORT_FORWARD_MULTIPLE
                putExtra(VmService.EXTRA_PORTS, portNumbers)
                putExtra(VmService.EXTRA_ENABLE, false)
            }
        val denyPending =
            PendingIntent.getService(
                context,
                firstPort * 2 + 2,
                denyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        return Notification.Builder(context, PORT_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.notif_app_port_title))
            .setContentText(context.getString(R.string.notif_app_port_content, comm, portsString))
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(pendingIntent)
            .addAction(
                Notification.Action.Builder(
                        null,
                        context.getString(R.string.notif_port_action_allow_once),
                        allowOncePending,
                    )
                    .build()
            )
            .addAction(
                Notification.Action.Builder(
                        null,
                        context.getString(R.string.notif_port_action_always_allow_app),
                        alwaysAllowAppPending,
                    )
                    .build()
            )
            .addAction(
                Notification.Action.Builder(
                        null,
                        context.getString(R.string.notif_port_action_deny),
                        denyPending,
                    )
                    .build()
            )
            .build()
    }

    private fun getPortSettingsPendingIntent(requestCode: Int): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_OPEN_SETTINGS_PORT
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        private const val COMBINED_PORT_NOTIFICATION_ID = 99999
        // Buffer delay to combine multiple port forwarding events into a single notification.
        private const val PORT_EVENT_BUFFER_DELAY_MS = 1000L
        internal const val PORT_CHANNEL_ID = "vm_port_channel"
    }
}
