import Foundation
import CoreBluetooth
import CoreLocation
import EventKit
import UIKit

final class BleCentralBridge: NSObject, ObservableObject {
    // Must match Wear OS BleUuids.kt identically
    private let bridgeServiceUUID = CBUUID(string: "A0E10001-7B42-4C88-9F1A-1234567890AB")
    private let healthTxCharUUID  = CBUUID(string: "A0E10002-7B42-4C88-9F1A-1234567890AB")
    private let syncRxCharUUID    = CBUUID(string: "A0E10003-7B42-4C88-9F1A-1234567890AB")
    private let cmdTxCharUUID     = CBUUID(string: "A0E10004-7B42-4C88-9F1A-1234567890AB")
    private let hidServiceUUID    = CBUUID(string: "1812")

    private var centralManager: CBCentralManager!
    private var watchPeripheral: CBPeripheral?
    private var syncRxChar: CBCharacteristic?
    private var healthTxChar: CBCharacteristic?
    private let eventStore = EKEventStore()
    private let locationManager = CLLocationManager()
    private var syncTimer: Timer?

    private var currentLat: Double = 21.0285
    private var currentLon: Double = 105.8542
    private var awaitingSyncAck = false

    @Published var isConnected = false
    @Published var connectedDeviceName = "Galaxy Watch 6"
    @Published var statusMessage = "Đang tìm Galaxy Watch 6..."
    @Published var heartRateBpm = 0
    @Published var stepCount = 0
    @Published var lastSyncText = "Chưa đồng bộ"
    @Published var weatherSummary = "Đang cập nhật..."
    @Published var weatherLocationName = "Hà Nội"
    @Published var nextEventTitle = "Chưa cấp quyền Lịch"

    // Diagnostics & live status
    @Published var rssiValue = 0
    @Published var phoneBatteryPercent = 100
    @Published var isHealthNotifyActive = false
    @Published var isCmdNotifyActive = false
    @Published var isSyncWriteReady = false
    @Published var lastWatchCommand = "Chưa có lệnh từ đồng hồ"
    @Published var syncSuccessCount = 0
    @Published var lastErrorText = ""
    @Published var lastActionFeedback = ""

    override init() {
        super.init()
        UIDevice.current.isBatteryMonitoringEnabled = true
        refreshBatteryPercent()

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(batteryLevelChanged),
            name: UIDevice.batteryLevelDidChangeNotification,
            object: nil
        )

        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyKilometer

        centralManager = CBCentralManager(
            delegate: self,
            queue: nil,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey: "com.nlstudio.watch6bridge.central",
                CBCentralManagerOptionShowPowerAlertKey: true
            ]
        )

        HealthSyncHelper.shared.requestAuthorizationIfAvailable()
        requestCalendarAccess()
        fetchWeather()

        syncTimer = Timer.scheduledTimer(withTimeInterval: 300, repeats: true) { [weak self] _ in
            self?.refreshBatteryPercent()
            self?.fetchWeather()
            self?.pushPhoneStatusToWatch()
        }
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        syncTimer?.invalidate()
    }

    @objc private func batteryLevelChanged() {
        refreshBatteryPercent()
    }

    private func refreshBatteryPercent() {
        let level = UIDevice.current.batteryLevel
        let pct = level >= 0 ? Int((level * 100).rounded()) : 100
        DispatchQueue.main.async {
            self.phoneBatteryPercent = pct
        }
    }

    func rescan() {
        guard centralManager.state == .poweredOn else {
            statusMessage = "Vui lòng bật Bluetooth trên iPhone"
            return
        }
        statusMessage = "Đang quét lại Galaxy Watch 6..."
        lastErrorText = ""
        let connected = centralManager.retrieveConnectedPeripherals(withServices: [bridgeServiceUUID, hidServiceUUID])
        if let existing = connected.first {
            connect(peripheral: existing)
        } else {
            centralManager.scanForPeripherals(withServices: [bridgeServiceUUID], options: [
                CBCentralManagerScanOptionAllowDuplicatesKey: false
            ])
        }
    }

    func requestCalendarAccess() {
        if #available(iOS 17.0, *) {
            eventStore.requestFullAccessToEvents { [weak self] granted, _ in
                DispatchQueue.main.async {
                    self?.nextEventTitle = granted ? (self?.readNextCalendarEvent() ?? "Trống lịch") : "Chưa cấp quyền Lịch"
                    self?.pushPhoneStatusToWatch()
                }
            }
        } else {
            eventStore.requestAccess(to: .event) { [weak self] granted, _ in
                DispatchQueue.main.async {
                    self?.nextEventTitle = granted ? (self?.readNextCalendarEvent() ?? "Trống lịch") : "Chưa cấp quyền Lịch"
                    self?.pushPhoneStatusToWatch()
                }
            }
        }
    }

    func requestWeatherLocationUpdate() {
        let status = locationManager.authorizationStatus
        switch status {
        case .authorizedWhenInUse, .authorizedAlways:
            setFeedback("Đang định vị GPS để lấy thời tiết...")
            locationManager.requestLocation()
        case .notDetermined:
            setFeedback("Vui lòng cấp quyền Vị trí để lấy thời tiết theo khu vực...")
            locationManager.requestWhenInUseAuthorization()
        default:
            weatherLocationName = "Hà Nội (Mặc định)"
            fetchWeather()
            setFeedback("Chưa cấp quyền GPS, đang cập nhật thời tiết mặc định.")
        }
    }

    func refreshAllAndPush() {
        refreshBatteryPercent()
        fetchWeather()
        pushPhoneStatusToWatch()
        watchPeripheral?.readRSSI()
        setFeedback("Đang đồng bộ Pin, Lịch & Thời tiết sang Watch 6...")
    }

    func pushPhoneStatusToWatch() {
        guard let peripheral = watchPeripheral, let rx = syncRxChar else {
            lastErrorText = "Watch 6 chưa sẵn sàng nhận dữ liệu sync."
            return
        }
        refreshBatteryPercent()
        let batteryLevel = UIDevice.current.batteryLevel
        let batteryPct = batteryLevel >= 0 ? Int((batteryLevel * 100).rounded()) : 100
        let eventText = readNextCalendarEvent() ?? "Trống lịch"

        DispatchQueue.main.async {
            self.nextEventTitle = eventText
        }

        let payload: [String: Any] = [
            "battery": batteryPct,
            "weather": weatherSummary,
            "nextEvent": eventText
        ]

        if let data = try? JSONSerialization.data(withJSONObject: payload) {
            awaitingSyncAck = true
            peripheral.writeValue(data, for: rx, type: .withResponse)
        }
    }

    func sendTestNotificationToWatch() {
        guard let peripheral = watchPeripheral, let rx = syncRxChar else {
            setFeedback("Watch 6 chưa kết nối BLE để gửi thông báo thử.")
            return
        }
        let payload: [String: Any] = [
            "action": "TEST_ALERT",
            "title": "Watch6 Bridge",
            "message": "Kết nối iPhone 13 Pro Max <-> Galaxy Watch 6 hoạt động hoàn hảo!"
        ]
        if let data = try? JSONSerialization.data(withJSONObject: payload) {
            peripheral.writeValue(data, for: rx, type: .withResponse)
            setFeedback("Đã gửi lệnh rung & thông báo thử sang Galaxy Watch 6!")
        }
    }

    func requestImmediateHealthFromWatch() {
        guard let peripheral = watchPeripheral else {
            setFeedback("Chưa kết nối Galaxy Watch 6.")
            return
        }
        if let hChar = healthTxChar {
            peripheral.readValue(for: hChar)
        }
        if let rx = syncRxChar,
           let data = try? JSONSerialization.data(withJSONObject: ["action": "REQ_HEALTH"]) {
            peripheral.writeValue(data, for: rx, type: .withResponse)
            setFeedback("Đã yêu cầu Watch 6 gửi nhịp tim & bước chân ngay.")
        }
    }

    private func setFeedback(_ msg: String) {
        DispatchQueue.main.async {
            self.lastActionFeedback = msg
        }
    }

    private func connect(peripheral: CBPeripheral) {
        watchPeripheral = peripheral
        peripheral.delegate = self
        centralManager.connect(peripheral, options: [
            CBConnectPeripheralOptionNotifyOnConnectionKey: true,
            CBConnectPeripheralOptionNotifyOnDisconnectionKey: true,
            CBConnectPeripheralOptionNotifyOnNotificationKey: true
        ])
    }

    private func readNextCalendarEvent() -> String? {
        let status = EKEventStore.authorizationStatus(for: .event)
        let allowed: Bool
        if #available(iOS 17.0, *) {
            allowed = (status == .fullAccess || status == .authorized)
        } else {
            allowed = (status == .authorized)
        }
        guard allowed else { return nil }

        let now = Date()
        let end = Calendar.current.date(byAdding: .hour, value: 24, to: now) ?? now
        let predicate = eventStore.predicateForEvents(withStart: now, end: end, calendars: nil)
        guard let first = eventStore.events(matching: predicate).sorted(by: { $0.startDate < $1.startDate }).first else {
            return nil
        }
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        return "\(df.string(from: first.startDate)) \(first.title ?? "")"
    }

    private func fetchWeather() {
        let urlStr = "https://api.open-meteo.com/v1/forecast?latitude=\(currentLat)&longitude=\(currentLon)&current_weather=true"
        guard let url = URL(string: urlStr) else { return }
        URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let current = json["current_weather"] as? [String: Any],
                  let temp = current["temperature"] as? Double else { return }
            let code = current["weathercode"] as? Int ?? 0
            let desc = Self.weatherDescription(code: code)
            DispatchQueue.main.async {
                self?.weatherSummary = "\(Int(temp.rounded()))°C \(desc)"
                if self?.isConnected == true {
                    self?.pushPhoneStatusToWatch()
                }
            }
        }.resume()
    }

    private static func weatherDescription(code: Int) -> String {
        switch code {
        case 0: return "Nắng"
        case 1, 2, 3: return "Có mây"
        case 45, 48: return "Sương mù"
        case 51...67, 80...82: return "Mưa"
        case 95...99: return "Giông"
        default: return "Mát"
        }
    }
}

extension BleCentralBridge: CLLocationManagerDelegate {
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        if status == .authorizedWhenInUse || status == .authorizedAlways {
            manager.requestLocation()
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        currentLat = loc.coordinate.latitude
        currentLon = loc.coordinate.longitude
        DispatchQueue.main.async {
            self.weatherLocationName = "Vị trí GPS"
        }
        fetchWeather()
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        DispatchQueue.main.async {
            self.weatherLocationName = "Hà Nội (Mặc định)"
        }
        fetchWeather()
    }
}

extension BleCentralBridge: CBCentralManagerDelegate, CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            rescan()
        } else {
            DispatchQueue.main.async {
                self.isConnected = false
                self.isHealthNotifyActive = false
                self.isCmdNotifyActive = false
                self.isSyncWriteReady = false
                self.statusMessage = "Bluetooth chưa bật"
            }
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral],
           let watch = peripherals.first {
            watchPeripheral = watch
            watch.delegate = self
            if watch.state == .connected {
                DispatchQueue.main.async {
                    self.isConnected = true
                    self.connectedDeviceName = watch.name ?? "Galaxy Watch 6"
                    self.statusMessage = "Đã kết nối: \(self.connectedDeviceName)"
                }
                watch.discoverServices([bridgeServiceUUID])
            }
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        central.stopScan()
        DispatchQueue.main.async {
            self.rssiValue = RSSI.intValue
            self.connectedDeviceName = peripheral.name ?? "Galaxy Watch 6"
            self.statusMessage = "Đã thấy \(self.connectedDeviceName), đang kết nối..."
        }
        connect(peripheral: peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        DispatchQueue.main.async {
            self.isConnected = true
            self.connectedDeviceName = peripheral.name ?? "Galaxy Watch 6"
            self.statusMessage = "Đã kết nối: \(self.connectedDeviceName)"
            self.lastErrorText = ""
        }
        peripheral.delegate = self
        peripheral.readRSSI()
        peripheral.discoverServices([bridgeServiceUUID])
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        DispatchQueue.main.async {
            self.isConnected = false
            self.isHealthNotifyActive = false
            self.isCmdNotifyActive = false
            self.isSyncWriteReady = false
            self.syncRxChar = nil
            self.healthTxChar = nil
            self.statusMessage = "Mất kết nối — iOS đang tự chờ kết nối lại..."
        }
        central.connect(peripheral, options: nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        if error == nil {
            DispatchQueue.main.async {
                self.rssiValue = RSSI.intValue
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let err = error {
            DispatchQueue.main.async {
                self.lastErrorText = "Lỗi đọc dịch vụ Watch 6: \(err.localizedDescription)"
            }
            return
        }
        peripheral.services?.forEach { service in
            if service.uuid == bridgeServiceUUID {
                peripheral.discoverCharacteristics([healthTxCharUUID, syncRxCharUUID, cmdTxCharUUID], for: service)
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        if let err = error {
            DispatchQueue.main.async {
                self.lastErrorText = "Lỗi khám phá kênh BLE: \(err.localizedDescription)"
            }
            return
        }
        service.characteristics?.forEach { char in
            switch char.uuid {
            case healthTxCharUUID:
                healthTxChar = char
                peripheral.setNotifyValue(true, for: char)
                peripheral.readValue(for: char)
            case cmdTxCharUUID:
                peripheral.setNotifyValue(true, for: char)
                peripheral.readValue(for: char)
            case syncRxCharUUID:
                syncRxChar = char
                DispatchQueue.main.async {
                    self.isSyncWriteReady = true
                }
                pushPhoneStatusToWatch()
            default:
                break
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        if let err = error {
            DispatchQueue.main.async {
                self.lastErrorText = "Cần bấm 'Ghép đôi' trên hộp thoại Bluetooth iPhone để đọc dữ liệu (\(err.localizedDescription))."
            }
            return
        }
        DispatchQueue.main.async {
            if characteristic.uuid == self.healthTxCharUUID {
                self.isHealthNotifyActive = characteristic.isNotifying
                if characteristic.isNotifying {
                    peripheral.readValue(for: characteristic)
                    self.requestImmediateHealthFromWatch()
                }
            } else if characteristic.uuid == self.cmdTxCharUUID {
                self.isCmdNotifyActive = characteristic.isNotifying
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == syncRxCharUUID else { return }
        DispatchQueue.main.async {
            if let err = error {
                self.awaitingSyncAck = false
                self.lastErrorText = "Chưa ghi được sang Watch 6 — hãy chấp nhận hộp thoại 'Ghép đôi Bluetooth' trên iPhone (\(err.localizedDescription))."
            } else {
                self.lastErrorText = ""
                if self.awaitingSyncAck {
                    self.awaitingSyncAck = false
                    let df = DateFormatter()
                    df.dateFormat = "HH:mm:ss"
                    self.lastSyncText = "Đã đồng bộ lúc \(df.string(from: Date()))"
                    self.syncSuccessCount += 1
                }
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if let err = error {
            DispatchQueue.main.async {
                self.lastErrorText = "Lỗi nhận dữ liệu từ Watch 6 — kiểm tra ghép đôi Bluetooth (\(err.localizedDescription))."
            }
            return
        }
        guard let data = characteristic.value else { return }

        if characteristic.uuid == healthTxCharUUID, data.count >= 8 {
            let bytes = [UInt8](data)
            let bpmU32 = UInt32(bytes[0]) | (UInt32(bytes[1]) << 8) | (UInt32(bytes[2]) << 16) | (UInt32(bytes[3]) << 24)
            let stepsU32 = UInt32(bytes[4]) | (UInt32(bytes[5]) << 8) | (UInt32(bytes[6]) << 16) | (UInt32(bytes[7]) << 24)
            let bpm = Int(Int32(bitPattern: bpmU32))
            let steps = Int(Int32(bitPattern: stepsU32))
            DispatchQueue.main.async {
                self.heartRateBpm = bpm
                self.stepCount = steps
                self.lastErrorText = ""
            }
            HealthSyncHelper.shared.saveMetrics(heartRateBpm: bpm, steps: steps)
            HealthHistoryStore.shared.recordSample(bpm: bpm, steps: steps)
        } else if characteristic.uuid == cmdTxCharUUID {
            let cmd = String(data: data, encoding: .utf8) ?? ""
            let df = DateFormatter()
            df.dateFormat = "HH:mm:ss"
            let timeStr = df.string(from: Date())
            DispatchQueue.main.async {
                self.lastWatchCommand = "\(cmd) (\(timeStr))"
            }
            if cmd == "FIND_PHONE" {
                AlarmPlayer.shared.startAlarm()
            } else if cmd == "STOP_FIND" {
                AlarmPlayer.shared.stopAlarm()
            }
        }
    }
}
