package com.nlstudio.watch6bridge.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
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
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.nlstudio.watch6bridge.AlertPopupActivity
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
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                    context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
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
        context.startForegroundService(serviceIntent)
        context.getSystemService(NotificationManager::class.java)?.cancel(uid)
        BridgeStateRepository.removeNotification(uid)
    }

    companion object {
        const val ACTION_POSITIVE = "com.nlstudio.watch6bridge.ACTION_ANCS_POSITIVE"
        const val ACTION_NEGATIVE = "com.nlstudio.watch6bridge.ACTION_ANCS_NEGATIVE"
        const val EXTRA_UID = "extra_uid"
        const val EXTRA_POSITIVE = "extra_positive"
    }
}

/**
 * Zero-AndroidX Foreground Service using pure Android Framework APIs.
 * Runs BLE and sensor tracking on a dedicated background HandlerThread and immediately wakes
 * the Galaxy Watch 6 screen & vibrates whenever a live iPhone notification or call arrives.
 */
class BridgeForegroundService : Service(), BridgeEventListener {

    private lateinit var bgThread: HandlerThread
    private lateinit var bgHandler: Handler
    private lateinit var bleEngine: IosBleBridgeEngine
    private lateinit var healthTracker: WatchHealthTracker
    private lateinit var notifManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notifManager = getSystemService(NotificationManager::class.java)
        createChannels()

        bgThread = HandlerThread("Watch6Ble", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        bgHandler = Handler(bgThread.looper)

        bleEngine = IosBleBridgeEngine(this, bgHandler, this)
        healthTracker = WatchHealthTracker(this, bgHandler) { hr, steps ->
            bleEngine.sendHealthMetrics(hr, steps)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasBluetoothPermissions()) {
            BridgeStateRepository.update(immediate = true) {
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
            ACTION_RESUBSCRIBE_ANCS -> bleEngine.resubscribeAncs()
            ACTION_REFRESH_BONDED -> bleEngine.refreshBondedDevices()
            ACTION_CONNECT_ADDRESS -> {
                intent.getStringExtra(EXTRA_ADDRESS)?.let { bleEngine.connectToBondedDevice(it) }
            }
            ACTION_PERFORM_ANCS -> {
                val uid = intent.getIntExtra(NotificationActionReceiver.EXTRA_UID, -1)
                val positive = intent.getBooleanExtra(NotificationActionReceiver.EXTRA_POSITIVE, true)
                if (uid != -1) {
                    bleEngine.performAncsAction(uid, positive)
                    if (BridgeStateRepository.current.activeIncomingCall?.uid == uid) {
                        BridgeStateRepository.update(immediate = true) { it.copy(activeIncomingCall = null) }
                    }
                    notifManager.cancel(uid)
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
                BridgeStateRepository.update(immediate = true) { it.copy(isFindingPhone = startFinding) }
                bleEngine.sendPhoneCommand(if (startFinding) "FIND_PHONE" else "STOP_FIND")
            }
            ACTION_LOCAL_TEST_ALERT -> {
                val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L)
                val fireTest = Runnable {
                    val uid = (System.currentTimeMillis() % 100000).toInt()
                    val testNotif = IosNotification(
                        uid = uid,
                        appId = "com.vng.zalo",
                        appName = "Zalo",
                        title = "Thông báo từ iPhone",
                        subtitle = "Watch6 Bridge v2.1",
                        message = "Hiển thị trực tiếp trên màn hình chờ Galaxy Watch 6 thành công!",
                        timestampMs = System.currentTimeMillis(),
                        categoryId = 0,
                        hasPositiveAction = true,
                        hasNegativeAction = true,
                        positiveLabel = "Mở",
                        negativeLabel = "Xóa"
                    )
                    BridgeStateRepository.addNotification(testNotif)
                    onIosNotificationPosted(testNotif, isPreExisting = false)
                }
                if (delayMs > 0L) {
                    bgHandler.postDelayed(fireTest, delayMs)
                } else {
                    fireTest.run()
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        healthTracker.stop()
        bleEngine.stop()
        bgThread.quitSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onIosNotificationPosted(notification: IosNotification, isPreExisting: Boolean) {
        val state = BridgeStateRepository.current
        val isCall = notification.categoryId == AncsNotificationEvent.CATEGORY_INCOMING_CALL

        if (isPreExisting && state.skipPreExistingNotifications && !isCall) {
            return
        }

        if (!canPostNotifications()) return

        val popupIntent = AlertPopupActivity.buildIntent(this, notification, isCall)
        val popupPendingIntent = PendingIntent.getActivity(
            this,
            notification.uid + 50000,
            popupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = PendingIntent.getActivity(
            this,
            notification.uid,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val channelId = if (isCall) CHANNEL_CALLS else CHANNEL_ALERTS
        val bodyText = buildString {
            if (notification.subtitle.isNotBlank()) append(notification.subtitle).append('\n')
            append(notification.message)
        }.trim()

        val builder = Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notif_bridge)
            .setContentTitle("${notification.appName}: ${notification.title}")
            .setContentText(notification.message.ifBlank { notification.subtitle })
            .setStyle(Notification.BigTextStyle().bigText(bodyText))
            .setCategory(if (isCall) Notification.CATEGORY_CALL else Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(notification.timestampMs)
            .setShowWhen(true)
            .setFullScreenIntent(popupPendingIntent, true)
            .setContentIntent(openAppIntent)
            .setAutoCancel(!isCall)
            .setOngoing(isCall)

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
            builder.addAction(Notification.Action.Builder(null, notification.positiveLabel, posIntent).build())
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
            builder.addAction(Notification.Action.Builder(null, notification.negativeLabel, negIntent).build())
        }

        notifManager.notify(notification.uid, builder.build())
        wakeScreenBriefly(isCall)
        vibrateForAlert(isCall)

        if (state.showWatchfacePopup || isCall) {
            try {
                Log.i("BridgeService", "startActivity AlertPopupActivity uid=${notification.uid}")
                startActivity(popupIntent)
            } catch (t: Throwable) {
                Log.e("BridgeService", "startActivity AlertPopupActivity failed: ${t.message}", t)
            }
        }
    }

    override fun onIosNotificationRemoved(uid: Int) {
        notifManager.cancel(uid)
        AlertPopupActivity.dismissIfShowing(uid)
    }

    private fun startAsForeground() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notif_bridge)
            .setContentTitle("Watch6 iOS Bridge")
            .setContentText("Đang giữ kết nối BLE mượt mà với iPhone")
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && hasBluetoothPermissions()) {
            startForeground(FOREGROUND_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(FOREGROUND_ID, notif)
        }
    }

    private fun createChannels() {
        notifManager.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Trạng thái kết nối iPhone", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        notifManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Thông báo iPhone (Nhanh)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Đổ chuông và rung ngay khi iPhone có thông báo mới"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 180, 80, 180)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        notifManager.createNotificationChannel(
            NotificationChannel(CHANNEL_CALLS, "Cuộc gọi đến iPhone", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Cảnh báo cuộc gọi đến từ iPhone"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 220, 400, 220, 400)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly(isCall: Boolean) {
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "watch6bridge:alertWake"
            )
            wl.acquire(if (isCall) 5000L else 3000L)
        } catch (_: Throwable) {
        }
    }

    private fun vibrateForAlert(isCall: Boolean) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            val pattern = if (isCall) longArrayOf(0, 350, 180, 350, 180, 350) else longArrayOf(0, 160, 70, 160)
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Throwable) {
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasHealthSensorPermission(): Boolean {
        val body = checkSelfPermission(Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED
        val activity = checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        val heart = checkSelfPermission("android.permission.health.READ_HEART_RATE") == PackageManager.PERMISSION_GRANTED
        return body || activity || heart
    }

    private fun canPostNotifications(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        private const val FOREGROUND_ID = 1001
        private const val CHANNEL_STATUS = "bridge_status_v2"
        private const val CHANNEL_ALERTS = "ios_alerts_v2"
        private const val CHANNEL_CALLS = "ios_calls_v2"

        const val ACTION_START = "com.nlstudio.watch6bridge.START"
        const val ACTION_RESTART_ADVERTISING = "com.nlstudio.watch6bridge.RESTART_ADV"
        const val ACTION_RESUBSCRIBE_ANCS = "com.nlstudio.watch6bridge.RESUBSCRIBE_ANCS"
        const val ACTION_REFRESH_BONDED = "com.nlstudio.watch6bridge.REFRESH_BONDED"
        const val ACTION_CONNECT_ADDRESS = "com.nlstudio.watch6bridge.CONNECT_ADDR"
        const val ACTION_PERFORM_ANCS = "com.nlstudio.watch6bridge.PERFORM_ANCS"
        const val ACTION_AMS_CMD = "com.nlstudio.watch6bridge.AMS_CMD"
        const val ACTION_SHUTTER = "com.nlstudio.watch6bridge.SHUTTER"
        const val ACTION_SYNC_HEALTH = "com.nlstudio.watch6bridge.SYNC_HEALTH"
        const val ACTION_FIND_PHONE = "com.nlstudio.watch6bridge.FIND_PHONE"
        const val ACTION_LOCAL_TEST_ALERT = "com.nlstudio.watch6bridge.LOCAL_TEST_ALERT"

        const val EXTRA_ADDRESS = "extra_address"
        const val EXTRA_AMS_CMD = "extra_ams_cmd"
        const val EXTRA_FIND_START = "extra_find_start"
        const val EXTRA_DELAY_MS = "extra_delay_ms"

        fun dispatch(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                this.action = action
                configure()
            }
            context.startForegroundService(intent)
        }
    }
}
