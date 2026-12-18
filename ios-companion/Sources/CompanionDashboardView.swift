import SwiftUI

struct CompanionDashboardView: View {
    @ObservedObject var bridge: BleCentralBridge
    @ObservedObject var alarm = AlarmPlayer.shared

    var body: some View {
        NavigationView {
            List {
                Section(header: Text("Trạng thái kết nối")) {
                    HStack {
                        Circle()
                            .fill(bridge.isConnected ? Color.green : Color.orange)
                            .frame(width: 12, height: 12)
                        Text(bridge.statusMessage)
                            .font(.subheadline)
                    }
                    Button("Quét & Kết nối lại") {
                        bridge.rescan()
                    }
                }

                if alarm.isPlaying {
                    Section {
                        Button(role: .destructive) {
                            alarm.stopAlarm()
                        } label: {
                            Label("Tắt còi Tìm iPhone", systemImage: "bell.slash.fill")
                                .font(.headline)
                        }
                    }
                }

                Section(header: Text("Sức khỏe từ Galaxy Watch 6")) {
                    HStack {
                        Label("Nhịp tim", systemImage: "heart.fill")
                            .foregroundColor(.red)
                        Spacer()
                        Text("\(bridge.heartRateBpm) bpm")
                            .bold()
                    }
                    HStack {
                        Label("Bước chân", systemImage: "figure.walk")
                            .foregroundColor(.green)
                        Spacer()
                        Text("\(bridge.stepCount)")
                            .bold()
                    }
                    Button("Đồng bộ sang Apple Health (Shortcuts)") {
                        HealthSyncHelper.shared.openShortcutsHealthBridge(
                            heartRateBpm: bridge.heartRateBpm,
                            steps: bridge.stepCount
                        )
                    }
                }

                Section(header: Text("Dữ liệu đẩy sang Watch 6")) {
                    HStack {
                        Text("Thời tiết")
                        Spacer()
                        Text(bridge.weatherSummary).foregroundColor(.secondary)
                    }
                    HStack {
                        Text("Lịch sắp tới")
                        Spacer()
                        Text(bridge.nextEventTitle).foregroundColor(.secondary).lineLimit(1)
                    }
                    HStack {
                        Text("Cập nhật")
                        Spacer()
                        Text(bridge.lastSyncText).foregroundColor(.secondary)
                    }
                    Button("Đẩy Pin, Lịch & Thời tiết ngay") {
                        bridge.pushPhoneStatusToWatch()
                    }
                }

                Section(header: Text("Hướng dẫn ANCS (Thông báo & Cuộc gọi)")) {
                    Text("1. Mở Cài đặt iPhone > Bluetooth.\n2. Chọn đồng hồ Watch6 iOS Bridge.\n3. Nhấn chữ (i) > Bật 'Chia sẻ thông báo hệ thống'.")
                        .font(.footnote)
                        .foregroundColor(.secondary)
                }
            }
            .navigationTitle("Watch6 iOS Bridge")
        }
    }
}
