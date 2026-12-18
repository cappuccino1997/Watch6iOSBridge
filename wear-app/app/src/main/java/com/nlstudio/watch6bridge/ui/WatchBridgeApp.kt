package com.nlstudio.watch6bridge.ui

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.*
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.nlstudio.watch6bridge.ble.AmsMediaController
import com.nlstudio.watch6bridge.model.*
import com.nlstudio.watch6bridge.service.BridgeForegroundService
import com.nlstudio.watch6bridge.service.NotificationActionReceiver
import kotlinx.coroutines.delay

@Composable
fun WatchBridgeApp(
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit
) {
    val state by BridgeStateRepository.state.collectAsState()
    val navController = rememberSwipeDismissableNavController()
    val context = LocalContext.current

    MaterialTheme(
        colors = Colors(
            primary = Color(0xFF38BDF8),
            primaryVariant = Color(0xFF0284C7),
            secondary = Color(0xFF34D399),
            background = Color.Black,
            surface = Color(0xFF1E293B),
            error = Color(0xFFEF4444),
            onPrimary = Color.Black,
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        Scaffold(
            timeText = { TimeText() },
            vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) }
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (!permissionsGranted) {
                    PermissionGateScreen(onRequestPermissions = onRequestPermissions)
                } else {
                    SwipeDismissableNavHost(
                        navController = navController,
                        startDestination = "home"
                    ) {
                        composable("home") {
                            HomeScreen(
                                state = state,
                                onNavigate = { navController.navigate(it) }
                            )
                        }
                        composable("pair") {
                            PairingScreen(state = state)
                        }
                        composable("inbox") {
                            InboxScreen(state = state)
                        }
                        composable("media") {
                            MediaScreen(state = state)
                        }
                        composable("camera") {
                            CameraShutterScreen(state = state)
                        }
                        composable("health") {
                            HealthAndToolsScreen(state = state)
                        }
                    }
                }

                // Incoming call full-screen overlay
                val call = state.activeIncomingCall
                if (call != null) {
                    IncomingCallOverlay(
                        call = call,
                        onAccept = {
                            BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_PERFORM_ANCS) {
                                putExtra(NotificationActionReceiver.EXTRA_UID, call.uid)
                                putExtra(NotificationActionReceiver.EXTRA_POSITIVE, true)
                            }
                        },
                        onDecline = {
                            BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_PERFORM_ANCS) {
                                putExtra(NotificationActionReceiver.EXTRA_UID, call.uid)
                                putExtra(NotificationActionReceiver.EXTRA_POSITIVE, false)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionGateScreen(onRequestPermissions: () -> Unit) {
    val listState = rememberScalingLazyListState()
    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Text(
                text = "Watch6 iOS Bridge",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = MaterialTheme.colors.primary,
                textAlign = TextAlign.Center
            )
        }
        item {
            Text(
                text = "Cần cấp quyền Bluetooth, Thông báo và Cảm biến để đồng bộ với iPhone 13 Pro Max.",
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(vertical = 6.dp)
            )
        }
        item {
            Button(
                onClick = onRequestPermissions,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Cấp quyền ngay", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun HomeScreen(
    state: BridgeUiState,
    onNavigate: (String) -> Unit
) {
    val context = LocalContext.current
    val listState = rememberScalingLazyListState()

    val isBatteryUnrestricted = remember {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    }

    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp)
    ) {
        item {
            val statusColor = when (state.connectionState) {
                BridgeConnectionState.CONNECTED -> Color(0xFF10B981)
                BridgeConnectionState.CONNECTING -> Color(0xFFF59E0B)
                else -> Color(0xFF38BDF8)
            }
            Card(
                onClick = { onNavigate("pair") },
                backgroundPainter = CardDefaults.cardBackgroundPainter(
                    startBackgroundColor = Color(0xFF0F172A),
                    endBackgroundColor = Color(0xFF1E293B)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Text(
                        text = state.connectionState.label,
                        color = statusColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = buildString {
                            append(if (state.isAncsReady) "ANCS ✓  " else "ANCS •  ")
                            append(if (state.isAmsReady) "Nhạc ✓  " else "Nhạc •  ")
                            append(if (state.isCompanionConnected) "App ✓" else "App •")
                        },
                        fontSize = 11.sp,
                        color = Color(0xFFCBD5E1)
                    )
                    if (state.phoneSync.batteryPercent != null || state.phoneSync.weatherSummary.isNotBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = buildString {
                                state.phoneSync.batteryPercent?.let { append("iPhone $it% ") }
                                if (state.phoneSync.weatherSummary.isNotBlank()) {
                                    append("• ${state.phoneSync.weatherSummary}")
                                }
                            },
                            fontSize = 11.sp,
                            color = Color(0xFF38BDF8),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (state.phoneSync.nextCalendarEvent.isNotBlank()) {
                        Text(
                            text = "Lịch: ${state.phoneSync.nextCalendarEvent}",
                            fontSize = 11.sp,
                            color = Color(0xFFFDE68A),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (!isBatteryUnrestricted) {
            item {
                Chip(
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    },
                    label = { Text("Tắt tối ưu pin (Chạy 24/7)", maxLines = 1) },
                    colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF7C2D12)),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        item {
            Chip(
                onClick = { onNavigate("inbox") },
                label = {
                    val count = state.notifications.size
                    Text("Thông báo ($count)", maxLines = 1)
                },
                secondaryLabel = {
                    val latest = state.notifications.firstOrNull()
                    Text(
                        latest?.let { "${it.appName}: ${it.title}" } ?: "Zalo, Messenger, SMS, Bank",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item {
            Chip(
                onClick = { onNavigate("media") },
                label = { Text("Điều khiển Nhạc", maxLines = 1) },
                secondaryLabel = {
                    Text(state.mediaState.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item {
            Chip(
                onClick = { onNavigate("camera") },
                label = { Text("Chụp ảnh iPhone", maxLines = 1) },
                secondaryLabel = {
                    Text(if (state.isHidReady) "HID Sẵn sàng" else "Mở Camera iPhone để chụp")
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item {
            Chip(
                onClick = { onNavigate("health") },
                label = { Text("Sức khỏe & Tìm iPhone", maxLines = 1) },
                secondaryLabel = {
                    Text("Nhịp tim: ${state.heartRateBpm} bpm • ${state.stepCount} bước")
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item {
            Chip(
                onClick = { onNavigate("pair") },
                label = { Text("Ghép đôi / Chọn iPhone", maxLines = 1) },
                secondaryLabel = { Text(state.statusNote, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors = ChipDefaults.secondaryChipColors(),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun PairingScreen(state: BridgeUiState) {
    val context = LocalContext.current
    val listState = rememberScalingLazyListState()

    LaunchedEffect(Unit) {
        BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_REFRESH_BONDED)
    }

    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp)
    ) {
        item {
            Text(
                text = "Kết nối iPhone",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = MaterialTheme.colors.primary
            )
        }
        item {
            Text(
                text = "1. Trên iPhone: Cài đặt > Bluetooth > chọn đồng hồ.\n2. Nhấn nút chữ (i) > Bật 'Chia sẻ thông báo hệ thống'.",
                fontSize = 11.sp,
                color = Color(0xFFCBD5E1),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }
        item {
            Chip(
                onClick = {
                    BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_RESTART_ADVERTISING)
                    BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_REFRESH_BONDED)
                },
                label = { Text("Phát lại BLE & Làm mới") },
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (state.bondedDevices.isNotEmpty()) {
            item {
                Text(
                    text = "Thiết bị đã ghép đôi:",
                    fontSize = 11.sp,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            items(state.bondedDevices) { dev ->
                Chip(
                    onClick = {
                        BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_CONNECT_ADDRESS) {
                            putExtra(BridgeForegroundService.EXTRA_ADDRESS, dev.address)
                        }
                    },
                    label = { Text(dev.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = { Text("Chạm để kết nối ANCS (${dev.address})", maxLines = 1) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun InboxScreen(state: BridgeUiState) {
    val context = LocalContext.current
    val listState = rememberScalingLazyListState()

    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Thông báo", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                CompactChip(
                    onClick = { BridgeStateRepository.clearAllNotifications() },
                    label = { Text("Xóa hết", fontSize = 10.sp) }
                )
            }
        }
        item {
            ToggleChip(
                checked = state.skipPreExistingNotifications,
                onCheckedChange = { checked ->
                    BridgeStateRepository.update { it.copy(skipPreExistingNotifications = checked) }
                },
                label = { Text("Không rung tin cũ", fontSize = 11.sp) },
                toggleControl = { Switch(checked = state.skipPreExistingNotifications) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (state.notifications.isEmpty()) {
            item {
                Text(
                    text = "Chưa có thông báo mới từ iPhone.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }
        } else {
            items(state.notifications, key = { it.uid }) { item ->
                Card(
                    onClick = {},
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Text(
                            text = item.appName,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colors.primary
                        )
                        if (item.title.isNotBlank()) {
                            Text(
                                text = item.title,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2
                            )
                        }
                        if (item.message.isNotBlank()) {
                            Text(
                                text = item.message,
                                fontSize = 11.sp,
                                color = Color(0xFFE2E8F0)
                            )
                        }
                        if (item.hasPositiveAction || item.hasNegativeAction) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (item.hasPositiveAction) {
                                    CompactChip(
                                        onClick = {
                                            BridgeForegroundService.dispatch(
                                                context,
                                                BridgeForegroundService.ACTION_PERFORM_ANCS
                                            ) {
                                                putExtra(NotificationActionReceiver.EXTRA_UID, item.uid)
                                                putExtra(NotificationActionReceiver.EXTRA_POSITIVE, true)
                                            }
                                            BridgeStateRepository.removeNotification(item.uid)
                                        },
                                        label = { Text(item.positiveLabel, fontSize = 10.sp) }
                                    )
                                }
                                if (item.hasNegativeAction) {
                                    CompactChip(
                                        onClick = {
                                            BridgeForegroundService.dispatch(
                                                context,
                                                BridgeForegroundService.ACTION_PERFORM_ANCS
                                            ) {
                                                putExtra(NotificationActionReceiver.EXTRA_UID, item.uid)
                                                putExtra(NotificationActionReceiver.EXTRA_POSITIVE, false)
                                            }
                                            BridgeStateRepository.removeNotification(item.uid)
                                        },
                                        label = { Text(item.negativeLabel, fontSize = 10.sp) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaScreen(state: BridgeUiState) {
    val context = LocalContext.current
    fun sendCmd(cmd: Byte) {
        BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_AMS_CMD) {
            putExtra(BridgeForegroundService.EXTRA_AMS_CMD, cmd)
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = state.mediaState.playerName.ifBlank { "Nhạc iPhone (AMS)" },
            fontSize = 11.sp,
            color = MaterialTheme.colors.primary,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = state.mediaState.title,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        if (state.mediaState.artist.isNotBlank()) {
            Text(
                text = state.mediaState.artist,
                fontSize = 11.sp,
                color = Color(0xFFCBD5E1),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompactButton(onClick = { sendCmd(AmsMediaController.CMD_PREVIOUS_TRACK) }) {
                Text("⏮")
            }
            Button(
                onClick = { sendCmd(AmsMediaController.CMD_TOGGLE_PLAY_PAUSE) },
                modifier = Modifier.size(48.dp)
            ) {
                Text(if (state.mediaState.isPlaying) "⏸" else "▶", fontSize = 16.sp)
            }
            CompactButton(onClick = { sendCmd(AmsMediaController.CMD_NEXT_TRACK) }) {
                Text("⏭")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CompactChip(
                onClick = { sendCmd(AmsMediaController.CMD_VOLUME_DOWN) },
                label = { Text("Vol -") }
            )
            CompactChip(
                onClick = { sendCmd(AmsMediaController.CMD_VOLUME_UP) },
                label = { Text("Vol +") }
            )
        }
    }
}

@Composable
private fun CameraShutterScreen(state: BridgeUiState) {
    val context = LocalContext.current
    var countdown by remember { mutableStateOf(0) }

    LaunchedEffect(countdown) {
        if (countdown > 0) {
            delay(1000L)
            countdown -= 1
            if (countdown == 0) {
                BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_SHUTTER)
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Chụp ảnh iPhone",
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = MaterialTheme.colors.primary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (state.isHidReady) "Mở Camera trên iPhone rồi bấm:" else "Cần ghép đôi Bluetooth để chụp qua phím Volume",
            fontSize = 10.sp,
            color = Color(0xFFCBD5E1),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(10.dp))
        Button(
            onClick = {
                BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_SHUTTER)
            },
            modifier = Modifier.fillMaxWidth(0.85f)
        ) {
            Text("📸 Chụp ngay", fontWeight = FontWeight.Bold)
        }
        Spacer(modifier = Modifier.height(6.dp))
        CompactChip(
            onClick = { if (countdown == 0) countdown = 3 },
            label = {
                Text(if (countdown > 0) "Đếm ngược: $countdown s..." else "⏱ Hẹn giờ 3 giây")
            }
        )
    }
}

@Composable
private fun HealthAndToolsScreen(state: BridgeUiState) {
    val context = LocalContext.current
    val listState = rememberScalingLazyListState()

    ScalingLazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(top = 28.dp, bottom = 36.dp, start = 10.dp, end = 10.dp)
    ) {
        item {
            Card(onClick = {}, modifier = Modifier.fillMaxWidth()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text("Sức khỏe Watch 6", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFF34D399))
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("❤️ ${state.heartRateBpm} bpm   •   👣 ${state.stepCount} bước", fontSize = 12.sp)
                }
            }
        }
        item {
            Chip(
                onClick = {
                    BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_SYNC_HEALTH)
                },
                label = { Text("Đồng bộ sang iPhone ngay") },
                secondaryLabel = {
                    Text(if (state.isCompanionConnected) "App iOS đang kết nối" else "Cần mở App iOS Companion")
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            Chip(
                onClick = {
                    val nextFind = !state.isFindingPhone
                    BridgeForegroundService.dispatch(context, BridgeForegroundService.ACTION_FIND_PHONE) {
                        putExtra(BridgeForegroundService.EXTRA_FIND_START, nextFind)
                    }
                },
                label = {
                    Text(if (state.isFindingPhone) "Tắt còi Tìm iPhone" else "🔔 Tìm iPhone (Hú còi)")
                },
                colors = ChipDefaults.chipColors(
                    backgroundColor = if (state.isFindingPhone) Color(0xFFDC2626) else Color(0xFF1E293B)
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun IncomingCallOverlay(
    call: IosNotification,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEE090D16))
            .padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("📞 Cuộc gọi iPhone", fontSize = 12.sp, color = Color(0xFF34D399), fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = call.title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            textAlign = TextAlign.Center,
            maxLines = 2
        )
        if (call.subtitle.isNotBlank()) {
            Text(call.subtitle, fontSize = 11.sp, color = Color(0xFFCBD5E1))
        }
        Spacer(modifier = Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(
                onClick = onDecline,
                colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFDC2626)),
                modifier = Modifier.size(54.dp)
            ) {
                Text("✕", fontSize = 18.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }
            Button(
                onClick = onAccept,
                colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFF10B981)),
                modifier = Modifier.size(54.dp)
            ) {
                Text("✓", fontSize = 18.sp, color = Color.Black, fontWeight = FontWeight.Bold)
            }
        }
    }
}
