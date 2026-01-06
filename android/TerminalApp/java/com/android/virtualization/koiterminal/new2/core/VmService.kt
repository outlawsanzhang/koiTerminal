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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.ui.MainActivity
import com.android.virtualization.koiterminal.new2.ui.main.SettingsViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class VmService : LifecycleService() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockTimeoutJob: Job? = null
    private var isAppInForeground = true
    private var lastUpdateProgress = -1L
    private lateinit var portNotificationHelper: PortNotificationHelper

    private val appLifecycleObserver =
        object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                isAppInForeground = true
                updateWakeLockState()
                VmController.setMemoryBalloonPercent(0)
            }

            override fun onStop(owner: LifecycleOwner) {
                isAppInForeground = false
                updateWakeLockState()
                VmController.setMemoryBalloonPercent(10)
            }
        }

    private val sharedPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SettingsViewModel.KEY_KEEP_AWAKE) {
            updateWakeLockState()
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onCreate() {
        super.onCreate()
        portNotificationHelper = PortNotificationHelper(this, lifecycleScope)
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, createRunNotification(VmState.Ready))

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TerminalApp:KeepAwake")

        val sharedPref = getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)

        ProcessLifecycleOwner.get().lifecycle.addObserver(appLifecycleObserver)

        monitorInstaller()
        monitorVmController()
        monitorPorts()
        updateWakeLockState()
    }

    override fun onDestroy() {
        super.onDestroy()
        val sharedPref = getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        sharedPref.unregisterOnSharedPreferenceChangeListener(sharedPrefListener)
        ProcessLifecycleOwner.get().lifecycle.removeObserver(appLifecycleObserver)
        releaseWakeLock()
    }

    private fun updateWakeLockState() {
        val sharedPref = getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        val keepAwakeMinutes = sharedPref.getInt(SettingsViewModel.KEY_KEEP_AWAKE, 0)

        val installState = Installer.installState.value
        val vmState = VmController.vmState.value
        val isInstalling = installState is InstallState.Installing
        val isStarting = vmState is VmState.Starting

        if (isInstalling || isStarting) {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
            wakeLockTimeoutJob?.cancel()
            wakeLockTimeoutJob = null
        } else if (isAppInForeground || keepAwakeMinutes == 0) {
            releaseWakeLock()
        } else {
            acquireWakeLock(keepAwakeMinutes)
        }

        // Update the main notification to show the "Keep awake" status
        if (vmState.isAlive) {
            val notification = createRunNotification(vmState)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLock(minutes: Int) {
        val timeoutMillis = minutes.toLong() * 60 * 1000
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(timeoutMillis)
        }
        wakeLockTimeoutJob?.cancel()
        wakeLockTimeoutJob = lifecycleScope.launch {
            delay(timeoutMillis)
            // When timeout occurs, reset the setting to Off
            val sharedPref =
                getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
            sharedPref.edit().putInt(SettingsViewModel.KEY_KEEP_AWAKE, 0).apply()
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        wakeLockTimeoutJob?.cancel()
        wakeLockTimeoutJob = null
    }

    private fun monitorPorts() {
        lifecycleScope.launch {
            var previousPorts = emptySet<Int>()
            VmController.ports.collect { currentPorts ->
                portNotificationHelper.onPortsChanged(currentPorts, previousPorts)
                previousPorts = currentPorts.map { it.port }.toSet()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun monitorInstaller() {
        lifecycleScope.launch {
            Installer.installState
                .flatMapLatest { state ->
                    if (state is InstallState.Installing) {
                        state.progress.map { p -> state to p }
                    } else {
                        flowOf(state to -1L)
                    }
                }
                .collect { (state, progress) ->
                    if (state is InstallState.Installing) {
                        val notification = createInstallNotificationIfNeeded(state, progress)
                        if (notification != null) {
                            getSystemService(NotificationManager::class.java)
                                .notify(NOTIFICATION_ID, notification)
                        }
                    } else {
                        lastUpdateProgress = -1L
                    }
                    updateWakeLockState()
                    checkStopSelf()
                }
        }
    }

    private fun monitorVmController() {
        lifecycleScope.launch {
            VmController.vmState.collect { state ->
                if (state.isAlive) {
                    val notification = createRunNotification(state)
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification)
                }
                updateWakeLockState()
                checkStopSelf()
            }
        }
    }

    private fun checkStopSelf() {
        val installState = Installer.installState.value
        val vmState = VmController.vmState.value

        val isInstalling = installState is InstallState.Installing

        if (!isInstalling && !vmState.isAlive) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_INSTALL -> Installer.cancelInstall()
            ACTION_STOP_VM -> VmController.stopInBackground()
            ACTION_TURN_OFF_KEEP_AWAKE -> {
                val sharedPref =
                    getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
                sharedPref.edit().putInt(SettingsViewModel.KEY_KEEP_AWAKE, 0).apply()
            }
            ACTION_PORT_FORWARD -> {
                val port = intent.getIntExtra(EXTRA_PORT, -1)
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, false)
                if (port != -1) {
                    VmController.enablePortForwarding(port, enable)
                    getSystemService(NotificationManager::class.java).cancel(port)
                }
            }
            ACTION_PORT_FORWARD_MULTIPLE -> {
                val ports = intent.getIntArrayExtra(EXTRA_PORTS)
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, false)
                portNotificationHelper.handlePortForwardMultiple(ports, enable)
            }
            ACTION_PORT_AUTO_FORWARD_ENABLE -> {
                val ports = intent.getIntArrayExtra(EXTRA_PORTS)
                portNotificationHelper.handleAutoForwardEnable(ports)
            }
            ACTION_PORT_FORWARD_APP_TRANSIENT -> {
                val comm = intent.getStringExtra(EXTRA_COMM) ?: ""
                val ports = intent.getIntArrayExtra(EXTRA_PORTS)
                portNotificationHelper.handleAppForwardTransient(comm, ports)
            }
            ACTION_PORT_FORWARD_APP_PERSISTED -> {
                val comm = intent.getStringExtra(EXTRA_COMM) ?: ""
                val ports = intent.getIntArrayExtra(EXTRA_PORTS)
                portNotificationHelper.handleAppForwardPersisted(comm, ports)
            }
        }
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_terminal_status_channel_id),
                NotificationManager.IMPORTANCE_LOW,
            )
        manager.createNotificationChannel(channel)

        val keepAwakeChannel =
            NotificationChannel(
                KEEP_AWAKE_CHANNEL_ID,
                getString(R.string.notif_keep_awake_channel_id),
                NotificationManager.IMPORTANCE_HIGH,
            )
        manager.createNotificationChannel(keepAwakeChannel)

        val portChannel =
            NotificationChannel(
                PortNotificationHelper.PORT_CHANNEL_ID,
                getString(R.string.notif_port_forwarding_channel_id),
                NotificationManager.IMPORTANCE_HIGH,
            )
        manager.createNotificationChannel(portChannel)
    }

    private fun getMainActivityPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun createInstallNotificationIfNeeded(
        state: InstallState.Installing,
        progress: Long,
    ): Notification? {
        // Ideally we should also monitor image size change from estimated to real one,
        // but this would be sufficient for progress bar at notification.
        val totalBytes = Installer.totalImageSizeBytes.value
        val isComplete = progress >= totalBytes

        val progressPercent = if (totalBytes > 0) (progress * 100.0 / totalBytes) else 0.0
        val lastProgressPercent =
            if (totalBytes > 0 && lastUpdateProgress >= 0) {
                (lastUpdateProgress * 100.0 / totalBytes)
            } else {
                -1.0
            }
        val meaningfulProgress = (progressPercent - lastProgressPercent) >= 1.0

        if (!isComplete && lastUpdateProgress != -1L && !meaningfulProgress) {
            return null
        }

        lastUpdateProgress = progress

        val total = totalBytes.toInt()
        val current = progress.toInt()
        val cancelIntent =
            Intent(this, VmService::class.java).apply { action = ACTION_CANCEL_INSTALL }
        val cancelPending =
            PendingIntent.getService(this, 1, cancelIntent, PendingIntent.FLAG_IMMUTABLE)

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_terminal_app_status_installing_content))
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(getMainActivityPendingIntent())
            .setProgress(total, current, total <= 0)
            .addAction(
                Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_close),
                        getString(android.R.string.cancel),
                        cancelPending,
                    )
                    .build()
            )
            .build()
    }

    private fun createRunNotification(state: VmState): Notification {
        val stopIntent = Intent(this, VmService::class.java).apply { action = ACTION_STOP_VM }
        val stopPending =
            PendingIntent.getService(this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        val sharedPref = getSharedPreferences(SettingsViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        val keepAwakeMinutes = sharedPref.getInt(SettingsViewModel.KEY_KEEP_AWAKE, 0)
        // WakeLock might be held by the system during installation or boot process (see
        // updateWakeLockState) to prevent the CPU from sleeping.
        // We only want to show the expanded "Keep awake" notification (with HIGH importance and
        // actions) if the user explicitly requested it via settings.
        val isUserRequestedKeepAwake = wakeLock?.isHeld == true && keepAwakeMinutes > 0
        val channelId = if (isUserRequestedKeepAwake) KEEP_AWAKE_CHANNEL_ID else CHANNEL_ID

        val builder =
            Notification.Builder(this, channelId)
                .setContentTitle(getString(R.string.app_name))
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentIntent(getMainActivityPendingIntent())

        if (isUserRequestedKeepAwake) {
            val turnOffIntent =
                Intent(this, VmService::class.java).apply { action = ACTION_TURN_OFF_KEEP_AWAKE }
            val turnOffPending =
                PendingIntent.getService(
                    this,
                    3,
                    turnOffIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )

            val settingsIntent =
                Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_OPEN_SETTINGS_KEEP_AWAKE
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            val settingsPending =
                PendingIntent.getActivity(
                    this,
                    4,
                    settingsIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )

            builder
                .setContentText(getString(R.string.notif_keep_awake_active))
                .addAction(
                    Notification.Action.Builder(
                            null,
                            getString(R.string.notif_action_turn_off_keep_awake),
                            turnOffPending,
                        )
                        .build()
                )
                .addAction(
                    Notification.Action.Builder(
                            null,
                            getString(R.string.notif_action_keep_awake_settings),
                            settingsPending,
                        )
                        .build()
                )
        } else {
            builder.addAction(
                Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_close),
                        getString(R.string.notif_action_close),
                        stopPending,
                    )
                    .build()
            )

            if (state is VmState.Starting) {
                builder.setContentText(
                    getString(R.string.notif_terminal_app_status_starting_content)
                )
            } else if (state is VmState.Running) {
                builder.setContentText(
                    getString(R.string.notif_terminal_app_status_running_content)
                )
            } else if (state is VmState.Stopping) {
                builder.setContentText(
                    getString(R.string.notif_terminal_app_status_shutting_down_content)
                )
            }
        }

        return builder.build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        const val ACTION_TURN_OFF_KEEP_AWAKE = "ACTION_TURN_OFF_KEEP_AWAKE"
        private const val ACTION_CANCEL_INSTALL = "ACTION_CANCEL_INSTALL"
        private const val ACTION_STOP_VM = "ACTION_STOP_VM"
        internal const val ACTION_PORT_FORWARD = "ACTION_PORT_FORWARD"
        internal const val ACTION_PORT_FORWARD_MULTIPLE = "ACTION_PORT_FORWARD_MULTIPLE"
        internal const val ACTION_PORT_AUTO_FORWARD_ENABLE = "ACTION_PORT_AUTO_FORWARD_ENABLE"
        internal const val ACTION_PORT_FORWARD_APP_TRANSIENT = "ACTION_PORT_FORWARD_APP_TRANSIENT"
        internal const val ACTION_PORT_FORWARD_APP_PERSISTED = "ACTION_PORT_FORWARD_APP_PERSISTED"
        internal const val EXTRA_PORT = "EXTRA_PORT"
        internal const val EXTRA_PORTS = "EXTRA_PORTS"
        internal const val EXTRA_COMM = "EXTRA_COMM"
        internal const val EXTRA_ENABLE = "EXTRA_ENABLE"
        private const val CHANNEL_ID = "vm_service_channel"

        private const val KEEP_AWAKE_CHANNEL_ID = "vm_keep_awake_channel"
    }
}
