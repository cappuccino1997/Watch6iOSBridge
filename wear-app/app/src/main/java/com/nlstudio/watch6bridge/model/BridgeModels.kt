package com.nlstudio.watch6bridge.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class IosNotification(
    val uid: Int,
    val appId: String,
    val appName: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val timestampMs: Long,
    val categoryId: Int,
    val hasPositiveAction: Boolean,
    val hasNegativeAction: Boolean,
    val positiveLabel: String = "Mở / Nghe",
    val negativeLabel: String = "Xóa / Tắt"
)

data class MediaTrackState(
    val playerName: String = "",
    val title: String = "Chưa có nhạc",
    val artist: String = "",
    val album: String = "",
    val isPlaying: Boolean = false,
    val volume: Float = 0.5f
)

data class PhoneSyncStatus(
    val batteryPercent: Int? = null,
    val weatherSummary: String = "",
    val nextCalendarEvent: String = "",
    val lastUpdatedMs: Long = 0L
)

data class BondedDeviceItem(
    val name: String,
    val address: String
)

enum class BridgeConnectionState(val label: String) {
    IDLE("Chưa khởi động"),
    ADVERTISING("Đang chờ iPhone"),
    CONNECTING("Đang kết nối..."),
    CONNECTED("Đã kết nối iPhone")
}

data class BridgeUiState(
    val connectionState: BridgeConnectionState = BridgeConnectionState.IDLE,
    val connectedDeviceName: String = "",
    val connectedDeviceAddress: String = "",
    val isAncsReady: Boolean = false,
    val isAmsReady: Boolean = false,
    val isCompanionConnected: Boolean = false,
    val isHidReady: Boolean = false,
    val skipPreExistingNotifications: Boolean = true,
    val activeIncomingCall: IosNotification? = null,
    val notifications: List<IosNotification> = emptyList(),
    val mediaState: MediaTrackState = MediaTrackState(),
    val phoneSync: PhoneSyncStatus = PhoneSyncStatus(),
    val heartRateBpm: Int = 0,
    val stepCount: Int = 0,
    val bondedDevices: List<BondedDeviceItem> = emptyList(),
    val statusNote: String = "Sẵn sàng ghép đôi",
    val isFindingPhone: Boolean = false
)

object IosAppMapper {
    private val bundleMap = mapOf(
        "com.vng.zalo" to "Zalo",
        "com.facebook.Messenger" to "Messenger",
        "com.facebook.Facebook" to "Facebook",
        "com.apple.MobileSMS" to "Tin nhắn / iMessage",
        "com.apple.mobilephone" to "Cuộc gọi",
        "net.whatsapp.WhatsApp" to "WhatsApp",
        "ph.telegra.Telegraph" to "Telegram",
        "com.google.Gmail" to "Gmail",
        "com.apple.mobilemail" to "Mail",
        "com.google.ios.youtube" to "YouTube",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.beeasy.shopee.vn" to "Shopee",
        "com.vietcombank.vcbdigibank" to "VCB Digibank",
        "vn.com.techcombank.bb.app" to "Techcombank",
        "com.mbbank.mb" to "MB Bank",
        "com.mservice.com.vn.MoMo" to "Ví MoMo",
        "com.vnpay.bidv" to "BIDV SmartBanking",
        "com.vietinbank.ipay" to "VietinBank iPay",
        "mobile.acb.com.vn" to "ACB ONE",
        "com.tpb.mb.gprsandroid" to "TPBank",
        "com.vnpay.vpbankonline" to "VPBank NEO",
        "com.apple.mobilecal" to "Lịch",
        "com.apple.reminders" to "Nhắc nhở",
        "com.grabtaxi.passenger" to "Grab",
        "com.spotify.client" to "Spotify"
    )

    fun resolveAppName(bundleId: String): String {
        if (bundleId.isBlank()) return "iPhone"
        bundleMap[bundleId]?.let { return it }
        // Case-insensitive partial fallback for common Vietnamese banks & messaging apps
        val lower = bundleId.lowercase()
        return when {
            "zalo" in lower -> "Zalo"
            "messenger" in lower -> "Messenger"
            "whatsapp" in lower -> "WhatsApp"
            "telegra" in lower -> "Telegram"
            "vietcombank" in lower || "vcb" in lower -> "Vietcombank"
            "techcombank" in lower -> "Techcombank"
            "mbbank" in lower -> "MB Bank"
            "momo" in lower -> "MoMo"
            "bidv" in lower -> "BIDV"
            "vietinbank" in lower -> "VietinBank"
            "vpbank" in lower -> "VPBank"
            "acb" in lower -> "ACB"
            "tpb" in lower -> "TPBank"
            "shopee" in lower -> "Shopee"
            "grab" in lower -> "Grab"
            "gmail" in lower -> "Gmail"
            "mobilesms" in lower -> "Tin nhắn"
            "mobilephone" in lower -> "Cuộc gọi"
            else -> bundleId.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }
}

object BridgeStateRepository {
    private val _state = MutableStateFlow(BridgeUiState())
    val state: StateFlow<BridgeUiState> = _state.asStateFlow()

    fun update(transform: (BridgeUiState) -> BridgeUiState) {
        _state.update(transform)
    }

    fun addNotification(notification: IosNotification) {
        _state.update { current ->
            val updatedList = (listOf(notification) + current.notifications.filterNot { it.uid == notification.uid })
                .take(40)
            val call = if (notification.categoryId == 1) notification else current.activeIncomingCall
            current.copy(
                notifications = updatedList,
                activeIncomingCall = call
            )
        }
    }

    fun removeNotification(uid: Int) {
        _state.update { current ->
            current.copy(
                notifications = current.notifications.filterNot { it.uid == uid },
                activeIncomingCall = if (current.activeIncomingCall?.uid == uid) null else current.activeIncomingCall
            )
        }
    }

    fun clearAllNotifications() {
        _state.update { it.copy(notifications = emptyList(), activeIncomingCall = null) }
    }
}
