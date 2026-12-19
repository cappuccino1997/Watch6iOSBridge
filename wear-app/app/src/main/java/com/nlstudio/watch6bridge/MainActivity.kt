package com.nlstudio.watch6bridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.nlstudio.watch6bridge.ble.AmsMediaController
import com.nlstudio.watch6bridge.model.BondedDeviceItem
import com.nlstudio.watch6bridge.model.BridgeConnectionState
import com.nlstudio.watch6bridge.model.BridgeStateRepository
import com.nlstudio.watch6bridge.model.BridgeUiState
import com.nlstudio.watch6bridge.model.IosNotification
import com.nlstudio.watch6bridge.service.BridgeForegroundService
import com.nlstudio.watch6bridge.service.NotificationActionReceiver

/**
 * Ultra-lightweight Native Android View UI for Galaxy Watch 6 (zero Compose, zero AndroidX).
 * Cold-starts instantly, scrolls smoothly at 60fps with rotary bezel support, and updates
 * TextViews in place without layout thrashing.
 */
class MainActivity : Activity() {

    private enum class Screen {
        HOME, INBOX, MEDIA, CAMERA, HEALTH, PAIR
    }

    private var currentScreen = Screen.HOME
    private val uiHandler = Handler(Looper.getMainLooper())
    private var density = 2f
    private var activeScrollView: ScrollView? = null

    // Root containers
    private lateinit var rootFrame: FrameLayout
    private lateinit var permGateView: View
    private lateinit var screenViews: Map<Screen, View>
    private lateinit var callOverlay: View

    // Home refs
    private lateinit var homeStatusTitle: TextView
    private lateinit var homeStatusBadges: TextView
    private lateinit var homePhoneMeta: TextView
    private lateinit var homeCalendarLine: TextView
    private lateinit var homeBatteryBtn: View
    private lateinit var homeInboxSub: TextView
    private lateinit var homeInboxTitle: TextView
    private lateinit var homeMediaSub: TextView
    private lateinit var homeCameraSub: TextView
    private lateinit var homeHealthSub: TextView
    private lateinit var homePairSub: TextView

    // Inbox refs
    private lateinit var inboxSkipSwitch: Switch
    private lateinit var inboxPopupSwitch: Switch
    private lateinit var inboxListContainer: LinearLayout
    private var lastInboxRef: List<IosNotification>? = null

    // Media refs
    private lateinit var mediaPlayerText: TextView
    private lateinit var mediaTitleText: TextView
    private lateinit var mediaArtistText: TextView
    private lateinit var mediaPlayPauseBtn: TextView

    // Camera refs
    private lateinit var cameraSubText: TextView
    private lateinit var cameraTimerBtn: TextView
    private var cameraCountdown = 0
    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (cameraCountdown > 0) {
                cameraCountdown--
                if (cameraCountdown == 0) {
                    cameraTimerBtn.text = "⏱ Hẹn giờ 3 giây"
                    BridgeForegroundService.dispatch(this@MainActivity, BridgeForegroundService.ACTION_SHUTTER)
                } else {
                    cameraTimerBtn.text = "Đếm ngược: ${cameraCountdown}s..."
                    uiHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    // Health refs
    private lateinit var healthMetricsText: TextView
    private lateinit var healthSyncSubText: TextView
    private lateinit var findPhoneBtn: TextView

    // Pair & Diagnostics refs
    private lateinit var pairDiagText: TextView
    private lateinit var pairErrorText: TextView
    private lateinit var pairBondedContainer: LinearLayout
    private var lastBondedRef: List<BondedDeviceItem>? = null

    // Call overlay refs
    private lateinit var callTitleText: TextView
    private lateinit var callSubtitleText: TextView
    private var activeCallUid: Int = -1

    private val stateListener: (BridgeUiState) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        buildUi()
        setContentView(rootFrame)

        if (hasCoreBluetoothPermissions()) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_START)
            showScreen(Screen.HOME)
            handleLaunchExtras(intent)
        } else {
            showPermissionGate()
            requestAllPermissions()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (hasCoreBluetoothPermissions()) {
            handleLaunchExtras(intent)
        }
    }

    private fun handleLaunchExtras(intent: Intent?) {
        if (intent?.getBooleanExtra("test_watchface_alert", false) == true) {
            intent.removeExtra("test_watchface_alert")
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_LOCAL_TEST_ALERT) {
                putExtra(BridgeForegroundService.EXTRA_DELAY_MS, 3500L)
            }
            moveTaskToBack(true)
        }
    }

    override fun onStart() {
        super.onStart()
        BridgeStateRepository.addListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        if (hasCoreBluetoothPermissions()) {
            updateBatteryButtonVisibility()
            if (permGateView.visibility == View.VISIBLE) {
                BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_START)
                showScreen(Screen.HOME)
            }
        }
    }

    override fun onStop() {
        BridgeStateRepository.removeListener(stateListener)
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(countdownRunnable)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (callOverlay.visibility == View.VISIBLE) {
            super.onBackPressed()
            return
        }
        if (permGateView.visibility != View.VISIBLE && currentScreen != Screen.HOME) {
            showScreen(Screen.HOME)
        } else {
            super.onBackPressed()
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL) * dp(44)
            activeScrollView?.smoothScrollBy(0, delta.toInt())
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            if (hasCoreBluetoothPermissions()) {
                BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_START)
                showScreen(Screen.HOME)
            } else {
                showPermissionGate()
            }
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }

        permGateView = buildPermissionGate()
        val home = buildHomeScreen()
        val inbox = buildInboxScreen()
        val media = buildMediaScreen()
        val camera = buildCameraScreen()
        val health = buildHealthScreen()
        val pair = buildPairScreen()
        callOverlay = buildIncomingCallOverlay()

        screenViews = mapOf(
            Screen.HOME to home,
            Screen.INBOX to inbox,
            Screen.MEDIA to media,
            Screen.CAMERA to camera,
            Screen.HEALTH to health,
            Screen.PAIR to pair
        )

        rootFrame.addView(permGateView)
        screenViews.values.forEach { v ->
            v.visibility = View.GONE
            rootFrame.addView(v)
        }
        callOverlay.visibility = View.GONE
        rootFrame.addView(callOverlay)
    }

    private fun showPermissionGate() {
        permGateView.visibility = View.VISIBLE
        screenViews.values.forEach { it.visibility = View.GONE }
        activeScrollView = permGateView as? ScrollView
    }

    private fun showScreen(screen: Screen) {
        currentScreen = screen
        permGateView.visibility = View.GONE
        screenViews.forEach { (key, view) ->
            view.visibility = if (key == screen) View.VISIBLE else View.GONE
        }
        val active = screenViews[screen]
        activeScrollView = active as? ScrollView
        activeScrollView?.scrollTo(0, 0)
        if (screen == Screen.PAIR) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_REFRESH_BONDED)
        }
        render(BridgeStateRepository.current)
    }

    private fun buildPermissionGate(): View {
        val (scroll, col) = makeScrollColumn()
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.addView(makeText("Watch6 iOS Bridge", 15f, COLOR_ACCENT, bold = true, center = true))
        col.addView(spacer(6))
        col.addView(
            makeText(
                "Cần cấp quyền Bluetooth, Thông báo & Cảm biến để nhận thông báo từ iPhone.",
                12f,
                COLOR_SUB,
                center = true
            )
        )
        col.addView(spacer(10))
        col.addView(makeButton("Cấp quyền ngay", COLOR_ACCENT, Color.BLACK) {
            requestAllPermissions()
        })
        return scroll
    }

    private fun buildHomeScreen(): View {
        val (scroll, col) = makeScrollColumn()

        // Status Card
        val statusCard = makeCard(COLOR_SURFACE_ALT).apply {
            setOnClickListener { showScreen(Screen.PAIR) }
        }
        homeStatusTitle = makeText("Đang khởi động...", 13f, COLOR_ACCENT, bold = true)
        homeStatusBadges = makeText("ANCS •  Nhạc •  App •", 10.5f, COLOR_SUB)
        homePhoneMeta = makeText("", 10.5f, COLOR_ACCENT).apply { visibility = View.GONE }
        homeCalendarLine = makeText("", 10.5f, COLOR_WARN).apply { visibility = View.GONE }
        statusCard.addView(homeStatusTitle)
        statusCard.addView(spacer(2))
        statusCard.addView(homeStatusBadges)
        statusCard.addView(homePhoneMeta)
        statusCard.addView(homeCalendarLine)
        col.addView(statusCard)
        col.addView(spacer(6))

        // Battery optimization CTA
        homeBatteryBtn = makeChip(
            title = "Tắt tối ưu pin (24/7)",
            subtitle = "Giữ thông báo luôn nổ tức thì",
            bg = COLOR_ORANGE_DARK
        ) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            } catch (_: Throwable) {
            }
        }
        col.addView(homeBatteryBtn)
        col.addView(spacer(6))

        val inboxRow = makeChipWithRefs("Thông báo (0)", "Zalo, Messenger, SMS, Bank", COLOR_SURFACE) {
            showScreen(Screen.INBOX)
        }
        homeInboxTitle = inboxRow.title
        homeInboxSub = inboxRow.sub
        col.addView(inboxRow.view)
        col.addView(spacer(6))

        val mediaRow = makeChipWithRefs("Điều khiển Nhạc", "Chưa có nhạc", COLOR_SURFACE) {
            showScreen(Screen.MEDIA)
        }
        homeMediaSub = mediaRow.sub
        col.addView(mediaRow.view)
        col.addView(spacer(6))

        val camRow = makeChipWithRefs("Chụp ảnh iPhone", "BLE Shutter", COLOR_SURFACE) {
            showScreen(Screen.CAMERA)
        }
        homeCameraSub = camRow.sub
        col.addView(camRow.view)
        col.addView(spacer(6))

        val healthRow = makeChipWithRefs("Sức khỏe & Tìm iPhone", "0 bpm • 0 bước", COLOR_SURFACE) {
            showScreen(Screen.HEALTH)
        }
        homeHealthSub = healthRow.sub
        col.addView(healthRow.view)
        col.addView(spacer(6))

        val pairRow = makeChipWithRefs("Kết nối & ANCS", "Sẵn sàng ghép đôi", COLOR_SURFACE_ALT) {
            showScreen(Screen.PAIR)
        }
        homePairSub = pairRow.sub
        col.addView(pairRow.view)

        updateBatteryButtonVisibility()
        return scroll
    }

    private fun buildInboxScreen(): View {
        val (scroll, col) = makeScrollColumn()

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        header.addView(makeSmallPill("‹", COLOR_SURFACE_ALT) { showScreen(Screen.HOME) })
        header.addView(makeText("  Thông báo", 13.5f, Color.WHITE, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        header.addView(makeSmallPill("Xóa", COLOR_RED_DARK) {
            BridgeStateRepository.clearAllNotifications()
        })
        col.addView(header)
        col.addView(spacer(6))

        val toggleRow = makeCard(COLOR_SURFACE).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toggleRow.addView(makeText("Không rung tin cũ", 11.5f, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        inboxSkipSwitch = Switch(this).apply {
            isChecked = BridgeStateRepository.current.skipPreExistingNotifications
            setOnCheckedChangeListener { _, checked ->
                BridgeStateRepository.update { it.copy(skipPreExistingNotifications = checked) }
            }
        }
        toggleRow.addView(inboxSkipSwitch)
        col.addView(toggleRow)
        col.addView(spacer(6))

        val popupToggleRow = makeCard(COLOR_SURFACE).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        popupToggleRow.addView(makeText("Hiện ra màn hình chờ", 11.5f, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        })
        inboxPopupSwitch = Switch(this).apply {
            isChecked = BridgeStateRepository.current.showWatchfacePopup
            setOnCheckedChangeListener { _, checked ->
                BridgeStateRepository.update { it.copy(showWatchfacePopup = checked) }
            }
        }
        popupToggleRow.addView(inboxPopupSwitch)
        col.addView(popupToggleRow)
        col.addView(spacer(6))

        inboxListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        col.addView(inboxListContainer)
        return scroll
    }

    private fun buildMediaScreen(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        col.addView(makeSmallPill("‹ Trang chủ", COLOR_SURFACE_ALT) { showScreen(Screen.HOME) })
        col.addView(spacer(8))
        mediaPlayerText = makeText("Nhạc iPhone (AMS)", 11f, COLOR_ACCENT, center = true)
        mediaTitleText = makeText("Chưa có nhạc", 14f, Color.WHITE, bold = true, center = true, maxLines = 1)
        mediaArtistText = makeText("", 11f, COLOR_SUB, center = true, maxLines = 1)
        col.addView(mediaPlayerText)
        col.addView(spacer(3))
        col.addView(mediaTitleText)
        col.addView(mediaArtistText)
        col.addView(spacer(10))

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        ctrlRow.addView(makeCircleBtn("⏮", 40, COLOR_SURFACE) { sendAms(AmsMediaController.CMD_PREVIOUS_TRACK) })
        ctrlRow.addView(hSpacer(10))
        mediaPlayPauseBtn = makeCircleBtn("▶", 50, COLOR_ACCENT, Color.BLACK) {
            sendAms(AmsMediaController.CMD_TOGGLE_PLAY_PAUSE)
        }
        ctrlRow.addView(mediaPlayPauseBtn)
        ctrlRow.addView(hSpacer(10))
        ctrlRow.addView(makeCircleBtn("⏭", 40, COLOR_SURFACE) { sendAms(AmsMediaController.CMD_NEXT_TRACK) })
        col.addView(ctrlRow)
        col.addView(spacer(8))

        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        volRow.addView(makeSmallPill("Vol -", COLOR_SURFACE) { sendAms(AmsMediaController.CMD_VOLUME_DOWN) })
        volRow.addView(hSpacer(10))
        volRow.addView(makeSmallPill("Vol +", COLOR_SURFACE) { sendAms(AmsMediaController.CMD_VOLUME_UP) })
        col.addView(volRow)
        return col
    }

    private fun buildCameraScreen(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(24), dp(18), dp(24))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        col.addView(makeSmallPill("‹ Trang chủ", COLOR_SURFACE_ALT) { showScreen(Screen.HOME) })
        col.addView(spacer(8))
        col.addView(makeText("Chụp ảnh iPhone", 14f, COLOR_ACCENT, bold = true, center = true))
        col.addView(spacer(4))
        cameraSubText = makeText("Mở Camera iPhone rồi bấm:", 10.5f, COLOR_SUB, center = true)
        col.addView(cameraSubText)
        col.addView(spacer(10))
        col.addView(makeButton("📸 Chụp ngay", COLOR_ACCENT, Color.BLACK) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_SHUTTER)
        })
        col.addView(spacer(8))
        cameraTimerBtn = makeSmallPill("⏱ Hẹn giờ 3 giây", COLOR_SURFACE) {
            if (cameraCountdown == 0) {
                cameraCountdown = 3
                cameraTimerBtn.text = "Đếm ngược: 3s..."
                uiHandler.postDelayed(countdownRunnable, 1000L)
            }
        }
        col.addView(cameraTimerBtn)
        return col
    }

    private fun buildHealthScreen(): View {
        val (scroll, col) = makeScrollColumn()
        col.addView(makeSmallPill("‹ Trang chủ", COLOR_SURFACE_ALT) { showScreen(Screen.HOME) })
        col.addView(spacer(8))

        val card = makeCard(COLOR_SURFACE).apply { gravity = Gravity.CENTER_HORIZONTAL }
        card.addView(makeText("Sức khỏe Watch 6", 12.5f, COLOR_GREEN, bold = true, center = true))
        card.addView(spacer(4))
        healthMetricsText = makeText("❤️ 0 bpm  •  👣 0 bước", 12f, Color.WHITE, center = true)
        card.addView(healthMetricsText)
        col.addView(card)
        col.addView(spacer(6))

        val syncRow = makeChipWithRefs("Đồng bộ sang iPhone", "Chạm để đẩy ngay", COLOR_SURFACE) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_SYNC_HEALTH)
        }
        healthSyncSubText = syncRow.sub
        col.addView(syncRow.view)
        col.addView(spacer(6))

        findPhoneBtn = makeButton("🔔 Tìm iPhone (Hú còi)", COLOR_SURFACE_ALT, Color.WHITE) {
            val nextFind = !BridgeStateRepository.current.isFindingPhone
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_FIND_PHONE) {
                putExtra(BridgeForegroundService.EXTRA_FIND_START, nextFind)
            }
        }
        col.addView(findPhoneBtn)
        return scroll
    }

    private fun buildPairScreen(): View {
        val (scroll, col) = makeScrollColumn()
        col.addView(makeSmallPill("‹ Trang chủ", COLOR_SURFACE_ALT) { showScreen(Screen.HOME) })
        col.addView(spacer(6))
        col.addView(makeText("Kết nối & ANCS v2", 13.5f, COLOR_ACCENT, bold = true, center = true))
        col.addView(spacer(4))

        val diagCard = makeCard(COLOR_SURFACE_ALT)
        pairDiagText = makeText("", 10.5f, COLOR_SUB)
        pairErrorText = makeText("", 10.5f, COLOR_RED).apply { visibility = View.GONE }
        diagCard.addView(pairDiagText)
        diagCard.addView(pairErrorText)
        col.addView(diagCard)
        col.addView(spacer(6))

        col.addView(makeButton("Kích hoạt lại ANCS", COLOR_GREEN, Color.BLACK) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_RESUBSCRIBE_ANCS)
        })
        col.addView(spacer(6))
        col.addView(makeButton("🔔 Thử báo màn hình chờ (3s)", COLOR_ORANGE_DARK, Color.WHITE) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_LOCAL_TEST_ALERT) {
                putExtra(BridgeForegroundService.EXTRA_DELAY_MS, 3500L)
            }
            moveTaskToBack(true)
        })
        col.addView(spacer(6))
        col.addView(makeButton("Phát lại BLE & Làm mới", COLOR_ACCENT, Color.BLACK) {
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_RESTART_ADVERTISING)
            BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_REFRESH_BONDED)
        })
        col.addView(spacer(6))
        col.addView(
            makeText(
                "Ghép mới trên iOS 27: Quên Watch trên iPhone -> Mở app Watch6 Bridge trên iPhone -> Bấm Quét & Ghép đôi.",
                10f,
                COLOR_SUB,
                center = true
            )
        )
        col.addView(spacer(6))

        pairBondedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        col.addView(pairBondedContainer)
        return scroll
    }

    private fun buildIncomingCallOverlay(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(242, 9, 13, 22))
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            isClickable = true
        }
        col.addView(makeText("📞 Cuộc gọi iPhone", 12f, COLOR_GREEN, bold = true, center = true))
        col.addView(spacer(6))
        callTitleText = makeText("", 16f, Color.WHITE, bold = true, center = true, maxLines = 2)
        callSubtitleText = makeText("", 11f, COLOR_SUB, center = true)
        col.addView(callTitleText)
        col.addView(callSubtitleText)
        col.addView(spacer(14))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        row.addView(makeCircleBtn("✕", 54, COLOR_RED_BRIGHT, Color.WHITE) {
            if (activeCallUid != -1) {
                dispatchAncsAction(activeCallUid, false)
            }
        })
        row.addView(hSpacer(18))
        row.addView(makeCircleBtn("✓", 54, COLOR_GREEN, Color.BLACK) {
            if (activeCallUid != -1) {
                dispatchAncsAction(activeCallUid, true)
            }
        })
        col.addView(row)
        return col
    }

    private fun render(state: BridgeUiState) {
        // Incoming call overlay takes priority over all screens
        val call = state.activeIncomingCall
        if (call != null) {
            activeCallUid = call.uid
            callTitleText.text = call.title
            callSubtitleText.text = call.subtitle
            callSubtitleText.visibility = if (call.subtitle.isBlank()) View.GONE else View.VISIBLE
            callOverlay.visibility = View.VISIBLE
        } else {
            activeCallUid = -1
            callOverlay.visibility = View.GONE
        }

        // Home (in-place updates, zero allocations/inflations)
        homeStatusTitle.text = state.connectionState.label
        homeStatusTitle.setTextColor(
            when (state.connectionState) {
                BridgeConnectionState.CONNECTED -> COLOR_GREEN
                BridgeConnectionState.CONNECTING -> COLOR_WARN
                else -> COLOR_ACCENT
            }
        )
        homeStatusBadges.text = buildString {
            append(if (state.isAncsReady) "ANCS ✓  " else "ANCS •  ")
            append(if (state.isAmsReady) "Nhạc ✓  " else "Nhạc •  ")
            append(if (state.isCompanionConnected) "App ✓" else "App •")
            if (state.ancsDeliveredCount > 0) append("  (${state.ancsDeliveredCount})")
        }
        val metaText = buildString {
            state.phoneSync.batteryPercent?.let { append("iPhone $it%") }
            if (state.phoneSync.weatherSummary.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(state.phoneSync.weatherSummary)
            }
        }
        homePhoneMeta.text = metaText
        homePhoneMeta.visibility = if (metaText.isEmpty()) View.GONE else View.VISIBLE

        if (state.phoneSync.nextCalendarEvent.isNotBlank()) {
            homeCalendarLine.text = "Lịch: ${state.phoneSync.nextCalendarEvent}"
            homeCalendarLine.visibility = View.VISIBLE
        } else {
            homeCalendarLine.visibility = View.GONE
        }

        homeInboxTitle.text = "Thông báo (${state.notifications.size})"
        homeInboxSub.text = state.notifications.firstOrNull()?.let { "${it.appName}: ${it.title}" }
            ?: "Zalo, Messenger, SMS, Bank"
        homeMediaSub.text = state.mediaState.title
        homeCameraSub.text = if (state.isHidReady) "HID BLE Sẵn sàng" else "Mở Camera iPhone để chụp"
        homeHealthSub.text = "${state.heartRateBpm} bpm • ${state.stepCount} bước"
        homePairSub.text = if (state.ancsLastError.isNotBlank()) state.ancsLastError else state.statusNote

        // Active sub-screen specific updates
        when (currentScreen) {
            Screen.INBOX -> {
                if (inboxSkipSwitch.isChecked != state.skipPreExistingNotifications) {
                    inboxSkipSwitch.isChecked = state.skipPreExistingNotifications
                }
                if (inboxPopupSwitch.isChecked != state.showWatchfacePopup) {
                    inboxPopupSwitch.isChecked = state.showWatchfacePopup
                }
                if (lastInboxRef !== state.notifications) {
                    lastInboxRef = state.notifications
                    rebuildInboxList(state.notifications)
                }
            }
            Screen.MEDIA -> {
                mediaPlayerText.text = state.mediaState.playerName.ifBlank { "Nhạc iPhone (AMS)" }
                mediaTitleText.text = state.mediaState.title
                mediaArtistText.text = state.mediaState.artist
                mediaArtistText.visibility = if (state.mediaState.artist.isBlank()) View.GONE else View.VISIBLE
                mediaPlayPauseBtn.text = if (state.mediaState.isPlaying) "⏸" else "▶"
            }
            Screen.CAMERA -> {
                cameraSubText.text = if (state.isHidReady) {
                    "Mở Camera trên iPhone rồi bấm:"
                } else {
                    "Cần ghép đôi Bluetooth để chụp qua phím Volume"
                }
            }
            Screen.HEALTH -> {
                healthMetricsText.text = "❤️ ${state.heartRateBpm} bpm  •  👣 ${state.stepCount} bước"
                healthSyncSubText.text = if (state.isCompanionConnected) "App iOS đang kết nối" else "Cần mở App iOS Companion"
                findPhoneBtn.text = if (state.isFindingPhone) "Tắt còi Tìm iPhone" else "🔔 Tìm iPhone (Hú còi)"
                findPhoneBtn.background = roundedRipple(if (state.isFindingPhone) COLOR_RED_BRIGHT else COLOR_SURFACE_ALT, 20)
            }
            Screen.PAIR -> {
                pairDiagText.text = buildString {
                    append("BLE phát: ${if (state.isAdvertising) "Đang phát (1 RPA)" else "Tắt"}\n")
                    append("Ghép đôi: ${state.bondStateLabel}\n")
                    append("ANCS: ${if (state.isAncsReady) "Sẵn sàng ✓" else "Chưa bật"}  •  AMS: ${if (state.isAmsReady) "✓" else "•"}\n")
                    append("App iOS: ${if (state.isCompanionConnected) "Đã nối ✓" else "Chờ"}  •  HID: ${if (state.isHidReady) "✓" else "•"}\n")
                    append("Sự kiện thô: ${state.ancsRawEventsCount}  •  Đã nổ: ${state.ancsDeliveredCount}")
                }
                if (state.ancsLastError.isNotBlank()) {
                    pairErrorText.text = "Lỗi: ${state.ancsLastError}"
                    pairErrorText.visibility = View.VISIBLE
                } else {
                    pairErrorText.visibility = View.GONE
                }
                if (lastBondedRef !== state.bondedDevices) {
                    lastBondedRef = state.bondedDevices
                    rebuildBondedList(state.bondedDevices)
                }
            }
            Screen.HOME -> Unit
        }
    }

    private fun rebuildInboxList(list: List<IosNotification>) {
        inboxListContainer.removeAllViews()
        if (list.isEmpty()) {
            inboxListContainer.addView(
                makeText("Chưa có thông báo mới từ iPhone.", 11.5f, COLOR_SUB, center = true).apply {
                    setPadding(0, dp(10), 0, dp(10))
                }
            )
            return
        }
        for (item in list) {
            val card = makeCard(COLOR_SURFACE)
            card.addView(makeText(item.appName, 10.5f, COLOR_ACCENT, bold = true))
            if (item.title.isNotBlank()) {
                card.addView(makeText(item.title, 12f, Color.WHITE, bold = true, maxLines = 2))
            }
            if (item.message.isNotBlank()) {
                card.addView(makeText(item.message, 11f, COLOR_TEXT_SOFT))
            }
            if (item.hasPositiveAction || item.hasNegativeAction) {
                card.addView(spacer(6))
                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                if (item.hasPositiveAction) {
                    actions.addView(makeSmallPill(item.positiveLabel, COLOR_GREEN_DARK) {
                        dispatchAncsAction(item.uid, true)
                        BridgeStateRepository.removeNotification(item.uid)
                    })
                    actions.addView(hSpacer(6))
                }
                if (item.hasNegativeAction) {
                    actions.addView(makeSmallPill(item.negativeLabel, COLOR_RED_DARK) {
                        dispatchAncsAction(item.uid, false)
                        BridgeStateRepository.removeNotification(item.uid)
                    })
                }
                card.addView(actions)
            }
            inboxListContainer.addView(card)
            inboxListContainer.addView(spacer(6))
        }
    }

    private fun rebuildBondedList(devices: List<BondedDeviceItem>) {
        pairBondedContainer.removeAllViews()
        if (devices.isEmpty()) return
        pairBondedContainer.addView(makeText("Thiết bị đã ghép đôi:", 10.5f, COLOR_SUB, center = true))
        pairBondedContainer.addView(spacer(4))
        for (dev in devices) {
            pairBondedContainer.addView(
                makeChip(dev.name, "Chạm để nối ANCS (${dev.address})", COLOR_SURFACE) {
                    BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_CONNECT_ADDRESS) {
                        putExtra(BridgeForegroundService.EXTRA_ADDRESS, dev.address)
                    }
                }
            )
            pairBondedContainer.addView(spacer(5))
        }
    }

    private fun dispatchAncsAction(uid: Int, positive: Boolean) {
        BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_PERFORM_ANCS) {
            putExtra(NotificationActionReceiver.EXTRA_UID, uid)
            putExtra(NotificationActionReceiver.EXTRA_POSITIVE, positive)
        }
    }

    private fun sendAms(cmd: Byte) {
        BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_AMS_CMD) {
            putExtra(BridgeForegroundService.EXTRA_AMS_CMD, cmd)
        }
    }

    private fun updateBatteryButtonVisibility() {
        val pm = getSystemService(PowerManager::class.java)
        val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        homeBatteryBtn.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION
        )
        try {
            packageManager.getPermissionInfo("android.permission.health.READ_HEART_RATE", 0)
            list.add("android.permission.health.READ_HEART_RATE")
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasCoreBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestAllPermissions() {
        requestPermissions(requiredPermissions(), REQ_PERMS)
    }

    // ---- Lightweight View Builders ----

    private data class ChipRefs(val view: LinearLayout, val title: TextView, val sub: TextView)

    private fun makeScrollColumn(): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Circular Watch 6 safe insets
            setPadding(dp(16), dp(28), dp(16), dp(48))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        scroll.addView(col)
        return scroll to col
    }

    private fun makeCard(bg: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedRipple(bg, 16)
        setPadding(dp(12), dp(9), dp(12), dp(9))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }

    private fun makeChip(title: String, subtitle: String, bg: Int, onClick: () -> Unit): LinearLayout {
        return makeChipWithRefs(title, subtitle, bg, onClick).view
    }

    private fun makeChipWithRefs(title: String, subtitle: String, bg: Int, onClick: () -> Unit): ChipRefs {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRipple(bg, 22)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val t = makeText(title, 12.5f, Color.WHITE, bold = true, maxLines = 1)
        val s = makeText(subtitle, 10.5f, COLOR_SUB, maxLines = 1)
        box.addView(t)
        box.addView(s)
        return ChipRefs(box, t, s)
    }

    private fun makeButton(text: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(fg)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = roundedRipple(bg, 22)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun makeSmallPill(text: String, bg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = roundedRipple(bg, 16)
        setPadding(dp(11), dp(6), dp(11), dp(6))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun makeCircleBtn(
        symbol: String,
        sizeDp: Int,
        bg: Int,
        fg: Int = Color.WHITE,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = symbol
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (sizeDp >= 50) 17f else 14f)
        setTextColor(fg)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        background = roundedRipple(bg, sizeDp / 2)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun makeText(
        text: String,
        sp: Float,
        color: Int,
        bold: Boolean = false,
        center: Boolean = false,
        maxLines: Int = 0
    ): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (center) gravity = Gravity.CENTER_HORIZONTAL
        if (maxLines > 0) {
            setMaxLines(maxLines)
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun roundedRipple(color: Int, radiusDp: Int): RippleDrawable {
        val shape = GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * density
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
    }

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(heightDp))
    }

    private fun hSpacer(widthDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private const val REQ_PERMS = 100

        private const val COLOR_BG = 0xFF000000.toInt()
        private const val COLOR_SURFACE = 0xFF1E293B.toInt()
        private const val COLOR_SURFACE_ALT = 0xFF0F172A.toInt()
        private const val COLOR_ACCENT = 0xFF38BDF8.toInt()
        private const val COLOR_GREEN = 0xFF34D399.toInt()
        private const val COLOR_GREEN_DARK = 0xFF065F46.toInt()
        private const val COLOR_WARN = 0xFFFDE68A.toInt()
        private const val COLOR_SUB = 0xFFCBD5E1.toInt()
        private const val COLOR_TEXT_SOFT = 0xFFE2E8F0.toInt()
        private const val COLOR_ORANGE_DARK = 0xFF7C2D12.toInt()
        private const val COLOR_RED_DARK = 0xFF7F1D1D.toInt()
        private const val COLOR_RED = 0xFFF87171.toInt()
        private const val COLOR_RED_BRIGHT = 0xFFDC2626.toInt()
    }
}
