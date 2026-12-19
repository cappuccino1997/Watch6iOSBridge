package com.nlstudio.watch6bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.nlstudio.watch6bridge.model.BridgeStateRepository
import com.nlstudio.watch6bridge.model.IosNotification
import com.nlstudio.watch6bridge.service.BridgeForegroundService
import com.nlstudio.watch6bridge.service.NotificationActionReceiver
import java.lang.ref.WeakReference

/**
 * Lightweight OLED popup Activity that wakes and displays iPhone notifications directly
 * over the Galaxy Watch 6 Watchface / AOD / Lock Screen ("màn hình chờ").
 */
class AlertPopupActivity : Activity() {

    private var density = 2f
    private val uiHandler = Handler(Looper.getMainLooper())
    private var currentUid = -1
    private var isCall = false

    private lateinit var appBadgeText: TextView
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var messageText: TextView
    private lateinit var actionsRow: LinearLayout
    private lateinit var scrollView: ScrollView

    private val autoDismissRunnable = Runnable {
        if (!isCall) {
            finishAndRemoveTask()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        activeRef = WeakReference(this)
        buildLayout()
        applyIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(autoDismissRunnable)
        if (activeRef?.get() === this) {
            activeRef = null
        }
        super.onDestroy()
    }

    private fun buildLayout() {
        scrollView = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                    scheduleAutoDismiss(EXTENDED_TIMEOUT_MS)
                }
                false
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(26), dp(18), dp(36))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }

        appBadgeText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.BLACK)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(COLOR_ACCENT)
                cornerRadius = 14f * density
            }
            setPadding(dp(10), dp(3), dp(10), dp(3))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(appBadgeText)
        col.addView(spacer(8))

        titleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(titleText)

        subtitleText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(COLOR_SUB)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(subtitleText)
        col.addView(spacer(6))

        val msgCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SURFACE)
                cornerRadius = 16f * density
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        messageText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_TEXT_SOFT)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        msgCard.addView(messageText)
        col.addView(msgCard)
        col.addView(spacer(10))

        actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        col.addView(actionsRow)
        col.addView(spacer(8))

        col.addView(makePill("Đóng", COLOR_SURFACE_ALT, Color.WHITE) {
            finishAndRemoveTask()
        })

        scrollView.addView(col)
        setContentView(scrollView)
    }

    private fun applyIntent(intent: Intent) {
        currentUid = intent.getIntExtra(EXTRA_UID, -1)
        isCall = intent.getBooleanExtra(EXTRA_IS_CALL, false)
        val appName = intent.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { "iPhone" }
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { appName }
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        val message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty()
        val hasPositive = intent.getBooleanExtra(EXTRA_HAS_POSITIVE, false)
        val hasNegative = intent.getBooleanExtra(EXTRA_HAS_NEGATIVE, false)
        val positiveLabel = intent.getStringExtra(EXTRA_POSITIVE_LABEL).orEmpty().ifBlank { if (isCall) "Nghe" else "Mở" }
        val negativeLabel = intent.getStringExtra(EXTRA_NEGATIVE_LABEL).orEmpty().ifBlank { if (isCall) "Từ chối" else "Xóa" }

        appBadgeText.text = if (isCall) "📞 $appName" else "$appName • Vừa xong"
        (appBadgeText.background as? GradientDrawable)?.setColor(if (isCall) COLOR_GREEN else COLOR_ACCENT)

        titleText.text = title
        subtitleText.text = subtitle
        subtitleText.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE

        val body = message.ifBlank { subtitle.ifBlank { "Thông báo mới từ iPhone" } }
        messageText.text = body
        scrollView.scrollTo(0, 0)

        actionsRow.removeAllViews()
        if (hasNegative) {
            actionsRow.addView(makePill(negativeLabel, if (isCall) COLOR_RED_BRIGHT else COLOR_RED_DARK, Color.WHITE) {
                if (currentUid != -1) {
                    dispatchAncsAction(currentUid, positive = false)
                }
                finishAndRemoveTask()
            })
            if (hasPositive) {
                actionsRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            }
        }
        if (hasPositive) {
            actionsRow.addView(makePill(positiveLabel, if (isCall) COLOR_GREEN else COLOR_GREEN_DARK, if (isCall) Color.BLACK else Color.WHITE) {
                if (currentUid != -1) {
                    dispatchAncsAction(currentUid, positive = true)
                }
                finishAndRemoveTask()
            })
        }
        actionsRow.visibility = if (hasPositive || hasNegative) View.VISIBLE else View.GONE

        scheduleAutoDismiss(INITIAL_TIMEOUT_MS)
    }

    private fun scheduleAutoDismiss(timeoutMs: Long) {
        uiHandler.removeCallbacks(autoDismissRunnable)
        if (!isCall) {
            uiHandler.postDelayed(autoDismissRunnable, timeoutMs)
        }
    }

    private fun dispatchAncsAction(uid: Int, positive: Boolean) {
        BridgeForegroundService.dispatch(this, BridgeForegroundService.ACTION_PERFORM_ANCS) {
            putExtra(NotificationActionReceiver.EXTRA_UID, uid)
            putExtra(NotificationActionReceiver.EXTRA_POSITIVE, positive)
        }
        BridgeStateRepository.removeNotification(uid)
    }

    private fun makePill(text: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(fg)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        val shape = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = 18f * density
        }
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(heightDp))
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private const val INITIAL_TIMEOUT_MS = 8_000L
        private const val EXTENDED_TIMEOUT_MS = 15_000L

        const val EXTRA_UID = "extra_uid"
        const val EXTRA_APP_NAME = "extra_app_name"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUBTITLE = "extra_subtitle"
        const val EXTRA_MESSAGE = "extra_message"
        const val EXTRA_IS_CALL = "extra_is_call"
        const val EXTRA_HAS_POSITIVE = "extra_has_positive"
        const val EXTRA_HAS_NEGATIVE = "extra_has_negative"
        const val EXTRA_POSITIVE_LABEL = "extra_positive_label"
        const val EXTRA_NEGATIVE_LABEL = "extra_negative_label"

        private const val COLOR_BG = 0xFF000000.toInt()
        private const val COLOR_SURFACE = 0xFF1E293B.toInt()
        private const val COLOR_SURFACE_ALT = 0xFF0F172A.toInt()
        private const val COLOR_ACCENT = 0xFF38BDF8.toInt()
        private const val COLOR_GREEN = 0xFF34D399.toInt()
        private const val COLOR_GREEN_DARK = 0xFF065F46.toInt()
        private const val COLOR_RED_DARK = 0xFF7F1D1D.toInt()
        private const val COLOR_RED_BRIGHT = 0xFFDC2626.toInt()
        private const val COLOR_SUB = 0xFFCBD5E1.toInt()
        private const val COLOR_TEXT_SOFT = 0xFFF1F5F9.toInt()

        @Volatile
        private var activeRef: WeakReference<AlertPopupActivity>? = null

        fun buildIntent(context: Context, notification: IosNotification, isCall: Boolean): Intent {
            return Intent(context, AlertPopupActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
                putExtra(EXTRA_UID, notification.uid)
                putExtra(EXTRA_APP_NAME, notification.appName)
                putExtra(EXTRA_TITLE, notification.title)
                putExtra(EXTRA_SUBTITLE, notification.subtitle)
                putExtra(EXTRA_MESSAGE, notification.message)
                putExtra(EXTRA_IS_CALL, isCall)
                putExtra(EXTRA_HAS_POSITIVE, notification.hasPositiveAction)
                putExtra(EXTRA_HAS_NEGATIVE, notification.hasNegativeAction)
                putExtra(EXTRA_POSITIVE_LABEL, notification.positiveLabel)
                putExtra(EXTRA_NEGATIVE_LABEL, notification.negativeLabel)
            }
        }

        fun dismissIfShowing(uid: Int) {
            val activity = activeRef?.get() ?: return
            activity.runOnUiThread {
                if (activity.currentUid == uid && !activity.isFinishing) {
                    activity.finishAndRemoveTask()
                }
            }
        }
    }
}
