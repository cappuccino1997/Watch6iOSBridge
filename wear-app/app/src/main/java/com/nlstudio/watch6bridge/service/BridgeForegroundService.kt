package com.nlstudio.watch6bridge.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.nlstudio.watch6bridge.MainActivity
import com.nlstudio.watch6bridge.R
import com.nlstudio.watch6bridge.ble.AncsNotificationEvent
import com.nlstudio.watch6bridge.ble.BridgeEventListener
import com.nlstudio.watch6bridge.ble.IosBleBridgeEngine
import com.nlstudio.watch6bridge.model.BridgeStateRepository
import com.nlstudio.watch6bridge.model.IosNotification
import com.nlstudio.watch6bridge.sensor.WatchHealthTracker

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val hasBt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            if (hasBt) {
                BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_START)
            }
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uid = intent.getIntExtra(EXTRA_UID, -1)
        if (uid == -1) return
        val positive = intent.action == ACTION_POSITIVE

        val serviceIntent = Intent(context, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_PERFORM_ANCS
            putExtra(EXTRA_UID, uid)
            putExtra(EXTRA_POSITIVE, positive)
        }
        ContextCompat.startForegroundService(context, serviceIntent)
        NotificationManagerCompat.from(context).cancel(uid)
        BridgeStateRepository.removeNotification(uid)
    }

    companion object {
        const val ACTION_POSITIVE = "com.nlstudio.watch6bridge.ACTION_ANCS_POSITIVE"
        const val ACTION_NEGATIVE = "com.nlstudio.watch6bridge.ACTION_ANCS_NEGATIVE"
        const val EXTRA_UID = "extra_uid"
        const val EXTRA_POSITIVE = "extra_positive"
    }
}

class BridgeForegroundService : Service(), BridgeEventListener {

    private lateinit var bleEngine: IosBleBridgeEngine
    private lateinit var healthTracker: WatchHealthTracker

    override fun onCreate() {
        super.onCreate()
        createChannels()
        bleEngine = IosBleBridgeEngine(this, this)
        healthTracker = WatchHealthTracker(this) { hr, steps ->
            bleEngine.sendHealthMetrics(hr, steps)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasBluetoothPermissions()) {
            BridgeStateRepository.update {
                it.copy(statusNote = "Chưa cấp đủ quyền Bluetooth")
            }
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()

        bleEngine.start()
        if (hasHealthSensorPermission()) {
            healthTracker.start()
        }

        when (intent?.action) {
            ACTION_RESTART_ADVERTISING -> bleEngine.restartAdvertising()
            ACTION_REFRESH_BONDED -> bleEngine.refreshBondedDevices()
            ACTION_CONNECT_ADDRESS -> {
                intent.getStringExtra(EXTRA_ADDRESS)?.let { bleEngine.connectToBondedDevice(it) }
            }
            ACTION_PERFORM_ANCS -> {
                val uid = intent.getIntExtra(NotificationActionReceiver.EXTRA_UID, -1)
                val positive = intent.getBooleanExtra(NotificationActionReceiver.EXTRA_POSITIVE, true)
                if (uid != -1) {
                    bleEngine.performAncsAction(uid, positive)
                    if (BridgeStateRepository.state.value.activeIncomingCall?.uid == uid) {
                        BridgeStateRepository.update { it.copy(activeIncomingCall = null) }
                    }
                    NotificationManagerCompat.from(this).cancel(uid)
                }
            }
            ACTION_AMS_CMD -> {
                val cmd = intent.getByteExtra(EXTRA_AMS_CMD, 0x02)
                bleEngine.sendAmsCommand(cmd)
            }
            ACTION_SHUTTER -> bleEngine.triggerCameraShutter()
            ACTION_SYNC_HEALTH -> healthTracker.forcePushNow()
            ACTION_FIND_PHONE -> {
                val startFinding = intent.getBooleanExtra(EXTRA_FIND_START, true)
                BridgeStateRepository.update { it.copy(isFindingPhone = startFinding) }
                bleEngine.sendPhoneCommand(if (startFinding) "FIND_PHONE" else "STOP_FIND")
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        healthTracker.stop()
        bleEngine.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onIosNotificationPosted(notification: IosNotification, isPreExisting: Boolean) {
        val state = BridgeStateRepository.state.value
        val isCall = notification.categoryId == AncsNotificationEvent.CATEGORY_INCOMING_CALL

        if (isPreExisting && state.skipPreExistingNotifications && !isCall) {
            // Still visible inside the in-app Inbox, just don't buzz wrist on initial connect
            return
        }

        if (!canPostNotifications()) return

        val openAppIntent = PendingIntent.getActivity(
            this,
            notification.uid,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val channelId = if (isCall) CHANNEL_CALLS else CHANNEL_ALERTS
        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("${notification.appName}: ${notification.title}")
            .setContentText(notification.message.ifBlank { notification.subtitle })
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        buildString {
                            if (notification.subtitle.isNotBlank()) append(notification.subtitle).append('\n')
                            append(notification.message)
                        }.trim()
                    )
            )
            .setContentIntent(openAppIntent)
            .setAutoCancel(!isCall)
            .setOngoing(isCall)
            .setPriority(if (isCall) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)

        if (isCall) {
            builder.setCategory(NotificationCompat.CATEGORY_CALL)
        }

        if (notification.hasPositiveAction) {
            val posIntent = PendingIntent.getBroadcast(
                this,
                notification.uid * 2 + 1,
                Intent(this, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_POSITIVE
                    putExtra(NotificationActionReceiver.EXTRA_UID, notification.uid)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, notification.positiveLabel, posIntent)
        }

        if (notification.hasNegativeAction) {
            val negIntent = PendingIntent.getBroadcast(
                this,
                notification.uid * 2 + 2,
                Intent(this, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_NEGATIVE
                    putExtra(NotificationActionReceiver.EXTRA_UID, notification.uid)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, notification.negativeLabel, negIntent)
        }

        NotificationManagerCompat.from(this).notify(notification.uid, builder.build())
        vibrateForAlert(isCall)
    }

    override fun onIosNotificationRemoved(uid: Int) {
        NotificationManagerCompat.from(this).cancel(uid)
    }

    private fun startAsForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Watch6 iOS Bridge")
            .setContentText("Đang duy trì kết nối BLE với iPhone")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (hasBluetoothPermissions()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && type != 0) {
                startForeground(FOREGROUND_ID, notif, type)
            } else {
                startForeground(FOREGROUND_ID, notif)
            }
        } else {
            startForeground(FOREGROUND_ID, notif)
        }
    }

    private fun createChannels() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Trạng thái kết nối iPhone", NotificationManager.IMPORTANCE_LOW)
        )
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Thông báo iPhone (Zalo, SMS...)", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 180, 90, 180)
            }
        )
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "Cuộc gọi đến iPhone", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 250, 400, 250, 400)
            }
        )
    }

    private fun vibrateForAlert(isCall: Boolean) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            val pattern = if (isCall) longArrayOf(0, 350, 200, 350, 200, 350) else longArrayOf(0, 160, 80, 160)
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Throwable) {
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasHealthSensorPermission(): Boolean {
        val body = ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED
        val activity = ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        val heart = ContextCompat.checkSelfPermission(this, "android.permission.health.READ_HEART_RATE") == PackageManager.PERMISSION_GRANTED
        return body || activity || heart
    }

    private fun canPostNotifications(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        private const val FOREGROUND_ID = 1001
        private const val CHANNEL_STATUS = "bridge_status"
        private const val CHANNEL_ALERTS = "ios_alerts"
        private const val CHANNEL_CALLS = "ios_calls"

        const val ACTION_START = "com.nlstudio.watch6bridge.START"
        const val ACTION_RESTART_ADVERTISING = "com.nlstudio.watch6bridge.RESTART_ADV"
        const val ACTION_REFRESH_BONDED = "com.nlstudio.watch6bridge.REFRESH_BONDED"
        const val ACTION_CONNECT_ADDRESS = "com.nlstudio.watch6bridge.CONNECT_ADDR"
        const val ACTION_PERFORM_ANCS = "com.nlstudio.watch6bridge.PERFORM_ANCS"
        const val ACTION_AMS_CMD = "com.nlstudio.watch6bridge.AMS_CMD"
        const val ACTION_SHUTTER = "com.nlstudio.watch6bridge.SHUTTER"
        const val ACTION_SYNC_HEALTH = "com.nlstudio.watch6bridge.SYNC_HEALTH"
        const val ACTION_FIND_PHONE = "com.nlstudio.watch6bridge.FIND_PHONE"

        const val EXTRA_ADDRESS = "extra_address"
        const val EXTRA_AMS_CMD = "extra_ams_cmd"
        const val EXTRA_FIND_START = "extra_find_start"

        fun dispatch(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                this.action = action
                configure()
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
