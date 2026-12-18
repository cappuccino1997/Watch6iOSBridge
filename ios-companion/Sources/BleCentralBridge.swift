import Foundation
import CoreBluetooth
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
    private let eventStore = EKEventStore()
    private var syncTimer: Timer?

    @Published var isConnected = false
    @Published var statusMessage = "Đang tìm Galaxy Watch 6..."
    @Published var heartRateBpm = 0
    @Published var stepCount = 0
    @Published var lastSyncText = "Chưa đồng bộ"
    @Published var weatherSummary = "Đang cập nhật..."
    @Published var nextEventTitle = "Chưa cấp quyền Lịch"

    override init() {
        super.init()
        UIDevice.current.isBatteryMonitoringEnabled = true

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
            self?.fetchWeather()
            self?.pushPhoneStatusToWatch()
        }
    }

    func rescan() {
        guard centralManager.state == .poweredOn else {
            statusMessage = "Vui lòng bật Bluetooth trên iPhone"
            return
        }
        statusMessage = "Đang quét lại Galaxy Watch 6..."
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
                    self?.nextEventTitle = granted ? (self?.readNextCalendarEvent() ?? "Không có lịch") : "Chưa cấp quyền Lịch"
                    self?.pushPhoneStatusToWatch()
                }
            }
        } else {
            eventStore.requestAccess(to: .event) { [weak self] granted, _ in
                DispatchQueue.main.async {
                    self?.nextEventTitle = granted ? (self?.readNextCalendarEvent() ?? "Không có lịch") : "Chưa cấp quyền Lịch"
                    self?.pushPhoneStatusToWatch()
                }
            }
        }
    }

    func pushPhoneStatusToWatch() {
        guard let peripheral = watchPeripheral, let rx = syncRxChar else { return }
        let batteryLevel = UIDevice.current.batteryLevel
        let batteryPct = batteryLevel >= 0 ? Int(batteryLevel * 100) : 100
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
            peripheral.writeValue(data, for: rx, type: .withResponse)
            DispatchQueue.main.async {
                let df = DateFormatter()
                df.dateFormat = "HH:mm:ss"
                self.lastSyncText = "Đã gửi lúc \(df.string(from: Date()))"
            }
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
        // Open-Meteo free no-API-key endpoint (defaults to Vietnam timezone coordinates: Hanoi 21.0285, 105.8542)
        guard let url = URL(string: "https://api.open-meteo.com/v1/forecast?latitude=21.0285&longitude=105.8542&current_weather=true") else { return }
        URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            guard let data = data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let current = json["current_weather"] as? [String: Any],
                  let temp = current["temperature"] as? Double else { return }
            let code = current["weathercode"] as? Int ?? 0
            let desc = Self.weatherDescription(code: code)
            DispatchQueue.main.async {
                self?.weatherSummary = "\(Int(temp.rounded()))°C \(desc)"
                self?.pushPhoneStatusToWatch()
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

extension BleCentralBridge: CBCentralManagerDelegate, CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            rescan()
        } else {
            DispatchQueue.main.async {
                self.isConnected = false
                self.statusMessage = "Bluetooth chưa bật"
            }
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral],
           let watch = peripherals.first {
            watchPeripheral = watch
            watch.delegate = self
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        central.stopScan()
        DispatchQueue.main.async {
            self.statusMessage = "Đã thấy \(peripheral.name ?? "Watch 6"), đang kết nối..."
        }
        connect(peripheral: peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        DispatchQueue.main.async {
            self.isConnected = true
            self.statusMessage = "Đã kết nối: \(peripheral.name ?? "Galaxy Watch 6")"
        }
        peripheral.delegate = self
        peripheral.discoverServices([bridgeServiceUUID])
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        DispatchQueue.main.async {
            self.isConnected = false
            self.statusMessage = "Mất kết nối — iOS đang tự chờ kết nối lại..."
        }
        central.connect(peripheral, options: nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        peripheral.services?.forEach { service in
            if service.uuid == bridgeServiceUUID {
                peripheral.discoverCharacteristics([healthTxCharUUID, syncRxCharUUID, cmdTxCharUUID], for: service)
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        service.characteristics?.forEach { char in
            switch char.uuid {
            case healthTxCharUUID, cmdTxCharUUID:
                peripheral.setNotifyValue(true, for: char)
                peripheral.readValue(for: char)
            case syncRxCharUUID:
                syncRxChar = char
                pushPhoneStatusToWatch()
            default:
                break
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let data = characteristic.value else { return }

        if characteristic.uuid == healthTxCharUUID, data.count >= 8 {
            let bytes = [UInt8](data)
            let bpmU32 = UInt32(bytes[0]) | (UInt32(bytes[1]) << 8) | (UInt32(bytes[2]) << 16) | (UInt32(bytes[3]) << 24)
            let stepsU32 = UInt32(bytes[4]) | (UInt32(bytes[5]) << 8) | (UInt32(bytes[6]) << 16) | (UInt32(bytes[7]) << 24)
            let bpm = Int32(bitPattern: bpmU32)
            let steps = Int32(bitPattern: stepsU32)
            DispatchQueue.main.async {
                self.heartRateBpm = Int(bpm)
                self.stepCount = Int(steps)
            }
            HealthSyncHelper.shared.saveMetrics(heartRateBpm: Int(bpm), steps: Int(steps))
        } else if characteristic.uuid == cmdTxCharUUID {
            let cmd = String(data: data, encoding: .utf8) ?? ""
            if cmd == "FIND_PHONE" {
                AlarmPlayer.shared.startAlarm()
            } else if cmd == "STOP_FIND" {
                AlarmPlayer.shared.stopAlarm()
            }
        }
    }
}
