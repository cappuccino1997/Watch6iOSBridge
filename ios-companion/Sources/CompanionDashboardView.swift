import SwiftUI

struct CompanionDashboardView: View {
    @ObservedObject var bridge: BleCentralBridge
    @ObservedObject var alarm = AlarmPlayer.shared
    @ObservedObject var history = HealthHistoryStore.shared

    @State private var showShortcutGuide = false
    @State private var copiedToast = ""

    var body: some View {
        TabView {
            dashboardTab
                .tabItem {
                    Label("Bảng điều khiển", systemImage: "applewatch.radiowaves.left.and.right")
                }

            healthTab
                .tabItem {
                    Label("Sức khỏe", systemImage: "heart.fill")
                }

            diagnosticsTab
                .tabItem {
                    Label("Kết nối & Kiểm tra", systemImage: "checkmark.shield.fill")
                }
        }
        .tint(Color(red: 0.22, green: 0.74, blue: 0.97))
        .preferredColorScheme(.dark)
        .sheet(isPresented: $showShortcutGuide) {
            ShortcutSetupSheet(bridge: bridge)
        }
    }

    // MARK: - Tab 1: Dashboard
    private var dashboardTab: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    heroHeaderCard

                    if alarm.isPlaying {
                        Button {
                            alarm.stopAlarm()
                        } label: {
                            HStack(spacing: 12) {
                                Image(systemName: "bell.slash.fill")
                                    .font(.title2)
                                Text("TẮT CÒI TÌM IPHONE NGAY")
                                    .fontWeight(.bold)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 16)
                            .background(
                                LinearGradient(
                                    colors: [Color.red, Color.orange],
                                    startPoint: .leading,
                                    endPoint: .trailing
                                )
                            )
                            .foregroundColor(.white)
                            .cornerRadius(18)
                        }
                    }

                    if !bridge.lastErrorText.isEmpty {
                        HStack(alignment: .top, spacing: 10) {
                            Image(systemName: "exclamationmark.triangle.fill")
                                .foregroundColor(.orange)
                            Text(bridge.lastErrorText)
                                .font(.caption)
                                .foregroundColor(.orange)
                            Spacer(minLength: 0)
                        }
                        .padding(14)
                        .background(Color.orange.opacity(0.14))
                        .cornerRadius(16)
                    }

                    if !bridge.lastActionFeedback.isEmpty {
                        HStack(spacing: 8) {
                            Image(systemName: "checkmark.circle.fill")
                                .foregroundColor(.green)
                            Text(bridge.lastActionFeedback)
                                .font(.caption)
                                .foregroundColor(.white.opacity(0.9))
                            Spacer()
                        }
                        .padding(12)
                        .background(Color.green.opacity(0.15))
                        .cornerRadius(14)
                    }

                    quickActionsGrid
                    liveHealthCard
                    phoneSyncCard
                }
                .padding(16)
            }
            .background(Color(red: 0.04, green: 0.06, blue: 0.11).ignoresSafeArea())
            .navigationTitle("Watch6 Bridge")
        }
    }

    private var heroHeaderCard: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 14) {
                Image("BridgeLogo")
                    .resizable()
                    .scaledToFill()
                    .frame(width: 62, height: 62)
                    .clipShape(RoundedRectangle(cornerRadius: 15, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 15, style: .continuous)
                            .stroke(Color.cyan.opacity(0.5), lineWidth: 1.5)
                    )

                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(bridge.isConnected ? Color.green : Color.orange)
                            .frame(width: 10, height: 10)
                            .shadow(color: bridge.isConnected ? .green : .orange, radius: 5)
                        Text(bridge.isConnected ? bridge.connectedDeviceName : "Đang chờ Galaxy Watch 6")
                            .font(.headline)
                            .lineLimit(1)
                    }
                    Text(bridge.statusMessage)
                        .font(.caption)
                        .foregroundColor(.secondary)
                        .lineLimit(2)
                    HStack(spacing: 10) {
                        Label("\(bridge.phoneBatteryPercent)%", systemImage: "battery.100")
                        if bridge.rssiValue != 0 {
                            Label("\(bridge.rssiValue) dBm", systemImage: "antenna.radiowaves.left.and.right")
                        }
                    }
                    .font(.caption2)
                    .foregroundColor(.cyan)
                }

                Spacer(minLength: 0)
            }

            HStack(spacing: 8) {
                StatusPill(title: "GATT Link", active: bridge.isConnected)
                StatusPill(title: "Health Notify", active: bridge.isHealthNotifyActive)
                StatusPill(title: "Sync Ready", active: bridge.isSyncWriteReady)
            }

            Button {
                bridge.rescan()
            } label: {
                HStack {
                    Image(systemName: "arrow.clockwise.circle.fill")
                    Text("Quét & Kết nối lại Galaxy Watch 6")
                        .fontWeight(.semibold)
                }
                .font(.subheadline)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
                .background(Color.cyan.opacity(0.18))
                .foregroundColor(.cyan)
                .cornerRadius(12)
            }
        }
        .padding(16)
        .background(
            LinearGradient(
                colors: [Color(red: 0.08, green: 0.13, blue: 0.24), Color(red: 0.07, green: 0.10, blue: 0.18)],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        )
        .cornerRadius(20)
        .overlay(
            RoundedRectangle(cornerRadius: 20)
                .stroke(Color.white.opacity(0.08), lineWidth: 1)
        )
    }

    private var quickActionsGrid: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Tác vụ nhanh 2 chiều")
                .font(.subheadline)
                .fontWeight(.semibold)
                .foregroundColor(.secondary)

            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                QuickActionTile(
                    icon: "bell.badge.fill",
                    title: "Báo thử lên Watch",
                    subtitle: "Rung & Test thông báo",
                    tint: .cyan
                ) {
                    bridge.sendTestNotificationToWatch()
                }

                QuickActionTile(
                    icon: "arrow.triangle.2.circlepath",
                    title: "Đẩy Pin, Lịch, Thời tiết",
                    subtitle: "Cập nhật ngay",
                    tint: .mint
                ) {
                    bridge.refreshAllAndPush()
                }

                QuickActionTile(
                    icon: "heart.text.square.fill",
                    title: "Lấy Sức khỏe ngay",
                    subtitle: "Đọc nhịp tim & bước",
                    tint: .pink
                ) {
                    bridge.requestImmediateHealthFromWatch()
                }

                QuickActionTile(
                    icon: alarm.isPlaying ? "speaker.slash.fill" : "speaker.wave.3.fill",
                    title: alarm.isPlaying ? "Tắt còi iPhone" : "Thử còi Tìm iPhone",
                    subtitle: alarm.isPlaying ? "Đang hú còi" : "Kiểm tra loa & rung",
                    tint: .orange
                ) {
                    if alarm.isPlaying {
                        alarm.stopAlarm()
                    } else {
                        alarm.startAlarm()
                    }
                }
            }
        }
    }

    private var liveHealthCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label("Sức khỏe từ Galaxy Watch 6", systemImage: "heart.fill")
                    .font(.headline)
                    .foregroundColor(.pink)
                Spacer()
                Text("Trực tiếp")
                    .font(.caption2)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color.pink.opacity(0.2))
                    .foregroundColor(.pink)
                    .cornerRadius(8)
            }

            let kmStr = String(format: "%.2f", HealthHistoryStore.estimatedDistanceKm(steps: bridge.stepCount))
            let kcalStr = "\(Int(HealthHistoryStore.estimatedCalories(steps: bridge.stepCount).rounded()))"

            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                MetricBox(title: "Nhịp tim", value: "\(bridge.heartRateBpm)", unit: "bpm", icon: "waveform.path.ecg", color: .red)
                MetricBox(title: "Bước chân", value: "\(bridge.stepCount)", unit: "bước", icon: "figure.walk", color: .green)
                MetricBox(title: "Quãng đường", value: kmStr, unit: "km", icon: "map.fill", color: .cyan)
                MetricBox(title: "Năng lượng", value: kcalStr, unit: "kcal", icon: "flame.fill", color: .orange)
            }
        }
        .padding(16)
        .background(Color(red: 0.08, green: 0.11, blue: 0.18))
        .cornerRadius(20)
    }

    private var phoneSyncCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label("Dữ liệu đẩy sang Watch 6", systemImage: "iphone.and.arrow.forward")
                    .font(.headline)
                    .foregroundColor(.cyan)
                Spacer()
                Button {
                    bridge.requestWeatherLocationUpdate()
                } label: {
                    Label("GPS", systemImage: "location.fill")
                        .font(.caption)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color.cyan.opacity(0.2))
                        .cornerRadius(10)
                }
            }

            InfoRow(title: "Thời tiết (\(bridge.weatherLocationName))", value: bridge.weatherSummary)
            InfoRow(title: "Lịch 24h tới", value: bridge.nextEventTitle)
            InfoRow(title: "Trạng thái gửi", value: bridge.lastSyncText)
        }
        .padding(16)
        .background(Color(red: 0.08, green: 0.11, blue: 0.18))
        .cornerRadius(20)
    }

    // MARK: - Tab 2: Health & Export
    private var healthTab: some View {
        NavigationStack {
            List {
                Section(header: Text("Tổng hợp trong ngày")) {
                    HStack {
                        MetricBox(title: "Nhịp tim hiện tại", value: "\(bridge.heartRateBpm)", unit: "bpm", icon: "heart.fill", color: .red)
                        MetricBox(title: "Cao nhất đã đo", value: "\(max(history.peakHeartRate, bridge.heartRateBpm))", unit: "bpm", icon: "bolt.heart.fill", color: .orange)
                    }
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets(top: 6, leading: 0, bottom: 6, trailing: 0))

                    HStack {
                        Text("Bước chân")
                        Spacer()
                        Text("\(bridge.stepCount) bước").bold().foregroundColor(.green)
                    }
                    HStack {
                        Text("Quãng đường ước tính")
                        Spacer()
                        Text(String(format: "%.2f km", HealthHistoryStore.estimatedDistanceKm(steps: bridge.stepCount))).foregroundColor(.secondary)
                    }
                    HStack {
                        Text("Calo tiêu thụ ước tính")
                        Spacer()
                        Text("\(Int(HealthHistoryStore.estimatedCalories(steps: bridge.stepCount).rounded())) kcal").foregroundColor(.secondary)
                    }
                }

                Section(header: Text("Lưu & Xuất dữ liệu Sức khỏe")) {
                    Button {
                        HealthSyncHelper.shared.copyHealthSummaryToClipboard(bpm: bridge.heartRateBpm, steps: bridge.stepCount)
                        copiedToast = "Đã sao chép báo cáo sức khỏe!"
                    } label: {
                        Label("Sao chép báo cáo Sức khỏe", systemImage: "doc.on.doc.fill")
                    }

                    ShareLink(
                        item: HealthSyncHelper.shared.exportCsvText(
                            records: history.records,
                            currentBpm: bridge.heartRateBpm,
                            currentSteps: bridge.stepCount
                        )
                    ) {
                        Label("Chia sẻ dữ liệu CSV / Lưu Tệp", systemImage: "square.and.arrow.up")
                    }

                    Button {
                        showShortcutGuide = true
                    } label: {
                        Label("Đồng bộ Apple Health qua Phím tắt", systemImage: "heart.circle.fill")
                            .foregroundColor(.pink)
                    }

                    if !copiedToast.isEmpty {
                        Text(copiedToast)
                            .font(.caption)
                            .foregroundColor(.green)
                    }
                }

                Section(header: HStack {
                    Text("Lịch sử đo từ Watch 6 (\(history.records.count))")
                    Spacer()
                    if !history.records.isEmpty {
                        Button("Xóa") {
                            history.clearHistory()
                        }
                        .font(.caption)
                    }
                }) {
                    if history.records.isEmpty {
                        Text("Chưa có lịch sử đo. Đeo Galaxy Watch 6 lên tay hoặc bấm 'Lấy Sức khỏe ngay' ở Bảng điều khiển.")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(history.records) { rec in
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(formatDate(rec.timestamp))
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                    Text("❤️ \(rec.bpm) bpm   •   👣 \(rec.steps) bước")
                                        .font(.subheadline)
                                        .fontWeight(.medium)
                                }
                                Spacer()
                            }
                        }
                    }
                }
            }
            .navigationTitle("Sức khỏe Watch 6")
        }
    }

    // MARK: - Tab 3: Diagnostics & Setup Guide
    private var diagnosticsTab: some View {
        NavigationStack {
            List {
                Section(header: Text("Kiểm tra toàn bộ chức năng")) {
                    DiagnosticRow(title: "1. Kết nối Bluetooth Low Energy (GATT)", ok: bridge.isConnected, detail: bridge.statusMessage)
                    DiagnosticRow(title: "2. Kênh nhận Sức khỏe (Health TX)", ok: bridge.isHealthNotifyActive, detail: bridge.isHealthNotifyActive ? "Đang bật Notify" : "Đang chờ bật Notify")
                    DiagnosticRow(title: "3. Kênh lệnh Watch -> iPhone (Cmd TX)", ok: bridge.isCmdNotifyActive, detail: bridge.lastWatchCommand)
                    DiagnosticRow(title: "4. Kênh đồng bộ iPhone -> Watch (Sync RX)", ok: bridge.isSyncWriteReady && bridge.syncSuccessCount > 0, detail: "Đã gửi thành công \(bridge.syncSuccessCount) lần")
                    DiagnosticRow(title: "5. Thời tiết & Lịch sắp tới", ok: !bridge.weatherSummary.contains("Đang"), detail: "\(bridge.weatherSummary) • \(bridge.nextEventTitle)")
                }

                Section(header: Text("1. Bật ANCS (Zalo, Messenger, Ngân hàng, Cuộc gọi)")) {
                    Text("""
                    • Bước 1: Mở ứng dụng Watch6 iOS Bridge trên Galaxy Watch 6 -> chọn "Ghép đôi / Chọn iPhone".
                    • Bước 2: Mở Cài đặt iPhone > Bluetooth -> chạm vào Galaxy Watch6 để ghép đôi (bấm "Ghép đôi" trên cả 2 thiết bị nếu hiện mã).
                    • Bước 3: Bấm nút chữ (i) bên cạnh đồng hồ trong Bluetooth iPhone -> BẬT "Chia sẻ thông báo hệ thống".
                    """)
                    .font(.footnote)
                    .foregroundColor(.secondary)
                }

                Section(header: Text("2. Điều khiển Nhạc (Apple Music, Spotify, YouTube)")) {
                    Text("Khi ANCS/Bluetooth đã ghép đôi và bật 'Chia sẻ thông báo hệ thống', mở tab Điều khiển Nhạc trên Galaxy Watch 6 để Play/Pause, chuyển bài và chỉnh âm lượng iPhone trực tiếp.")
                        .font(.footnote)
                        .foregroundColor(.secondary)
                }

                Section(header: Text("3. Chụp ảnh Camera từ xa")) {
                    Text("Mở ứng dụng Camera mặc định trên iPhone -> vào mục 'Chụp ảnh iPhone' trên Galaxy Watch 6 -> nhấn Chụp ngay hoặc Hẹn giờ 3 giây (hoạt động qua HID Volume Up khi đã ghép đôi Bluetooth).")
                        .font(.footnote)
                        .foregroundColor(.secondary)
                }
            }
            .navigationTitle("Kiểm tra & Hướng dẫn")
        }
    }

    private func formatDate(_ date: Date) -> String {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss dd/MM"
        return df.string(from: date)
    }
}

// MARK: - Helper Subviews

private struct StatusPill: View {
    let title: String
    let active: Bool

    var body: some View {
        HStack(spacing: 4) {
            Circle()
                .fill(active ? Color.green : Color.gray)
                .frame(width: 6, height: 6)
            Text(title)
                .font(.caption2)
                .fontWeight(.medium)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 5)
        .background(active ? Color.green.opacity(0.16) : Color.white.opacity(0.08))
        .foregroundColor(active ? .green : .secondary)
        .cornerRadius(10)
    }
}

private struct QuickActionTile: View {
    let icon: String
    let title: String
    let subtitle: String
    let tint: Color
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 6) {
                Image(systemName: icon)
                    .font(.title3)
                    .foregroundColor(tint)
                Text(title)
                    .font(.subheadline)
                    .fontWeight(.semibold)
                    .foregroundColor(.white)
                    .multilineTextAlignment(.leading)
                Text(subtitle)
                    .font(.caption2)
                    .foregroundColor(.secondary)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, minHeight: 88, alignment: .leading)
            .padding(12)
            .background(Color(red: 0.08, green: 0.11, blue: 0.18))
            .cornerRadius(16)
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(tint.opacity(0.25), lineWidth: 1)
            )
        }
    }
}

private struct MetricBox: View {
    let title: String
    let value: String
    let unit: String
    let icon: String
    let color: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 5) {
                Image(systemName: icon)
                    .foregroundColor(color)
                    .font(.caption)
                Text(title)
                    .font(.caption)
                    .foregroundColor(.secondary)
            }
            HStack(alignment: .lastTextBaseline, spacing: 4) {
                Text(value)
                    .font(.title2)
                    .fontWeight(.bold)
                    .foregroundColor(.white)
                Text(unit)
                    .font(.caption2)
                    .foregroundColor(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(12)
        .background(Color.white.opacity(0.05))
        .cornerRadius(14)
    }
}

private struct InfoRow: View {
    let title: String
    let value: String

    var body: some View {
        HStack {
            Text(title)
                .font(.subheadline)
                .foregroundColor(.secondary)
            Spacer()
            Text(value)
                .font(.subheadline)
                .fontWeight(.medium)
                .lineLimit(1)
        }
    }
}

private struct DiagnosticRow: View {
    let title: String
    let ok: Bool
    let detail: String

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: ok ? "checkmark.circle.fill" : "clock.badge.exclamationmark.fill")
                .foregroundColor(ok ? .green : .orange)
                .padding(.top, 2)
            VStack(alignment: .leading, spacing: 3) {
                Text(title)
                    .font(.subheadline)
                    .fontWeight(.medium)
                Text(detail)
                    .font(.caption)
                    .foregroundColor(.secondary)
            }
        }
    }
}

private struct ShortcutSetupSheet: View {
    @ObservedObject var bridge: BleCentralBridge
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text("Vì ứng dụng được cài bằng Free Apple ID qua Sideloadly (Apple giới hạn quyền HealthKit trực tiếp), bạn có thể ghi dữ liệu sang ứng dụng Sức khỏe (Apple Health) bằng Phím tắt Watch6Health:")
                        .font(.subheadline)
                        .foregroundColor(.secondary)

                    VStack(alignment: .leading, spacing: 10) {
                        Text("Lựa chọn 1: Tạo phím tắt 'Watch6Health' (chỉ làm 1 lần)")
                            .font(.headline)
                        Text("""
                        1. Nhấn nút bên dưới để sao chép tên "Watch6Health" & mở ứng dụng Phím tắt.
                        2. Đặt tên phím tắt mới là: Watch6Health
                        3. Thêm tác vụ: Lấy Từ điển từ Đầu vào (Bảng nhớ tạm) -> Ghi mẫu Sức khỏe (Nhịp tim / Số bước).
                        """)
                        .font(.footnote)
                        .foregroundColor(.secondary)

                        Button {
                            HealthSyncHelper.shared.openShortcutsAppToCreate()
                        } label: {
                            Label("Mở Phím tắt để tạo 'Watch6Health'", systemImage: "plus.app.fill")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(Color.cyan)
                                .foregroundColor(.black)
                                .fontWeight(.bold)
                                .cornerRadius(12)
                        }
                    }
                    .padding(14)
                    .background(Color.white.opacity(0.06))
                    .cornerRadius(16)

                    VStack(alignment: .leading, spacing: 10) {
                        Text("Lựa chọn 2: Đã tạo phím tắt 'Watch6Health'")
                            .font(.headline)
                        Text("Nếu bạn đã tạo xong phím tắt tên Watch6Health trên iPhone, nhấn nút dưới để đẩy \(bridge.heartRateBpm) bpm & \(bridge.stepCount) bước ngay.")
                            .font(.footnote)
                            .foregroundColor(.secondary)

                        Button {
                            HealthSyncHelper.shared.runWatch6HealthShortcut(
                                heartRateBpm: bridge.heartRateBpm,
                                steps: bridge.stepCount
                            )
                        } label: {
                            Label("Chạy phím tắt 'Watch6Health' ngay", systemImage: "play.fill")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(Color.pink)
                                .foregroundColor(.white)
                                .fontWeight(.bold)
                                .cornerRadius(12)
                        }
                    }
                    .padding(14)
                    .background(Color.white.opacity(0.06))
                    .cornerRadius(16)
                }
                .padding(16)
            }
            .navigationTitle("Đồng bộ Apple Health")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Đóng") { dismiss() }
                }
            }
        }
        .preferredColorScheme(.dark)
    }
}
