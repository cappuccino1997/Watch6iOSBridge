import Foundation
import UIKit
#if ENABLE_HEALTHKIT
import HealthKit
#endif

struct HealthSampleRecord: Codable, Identifiable, Equatable {
    let id: UUID
    let timestamp: Date
    let bpm: Int
    let steps: Int
}

/// Persists recent Galaxy Watch 6 health readings locally so they are always available
/// even when sideloaded with a Free Apple ID (without paid HealthKit entitlements).
final class HealthHistoryStore: ObservableObject {
    static let shared = HealthHistoryStore()

    private let storageKey = "watch6_health_history_v1"
    private let maxRecords = 50

    @Published private(set) var records: [HealthSampleRecord] = []

    private init() {
        load()
    }

    var peakHeartRate: Int {
        records.map(\.bpm).filter { $0 > 0 }.max() ?? 0
    }

    func recordSample(bpm: Int, steps: Int) {
        guard bpm > 0 || steps > 0 else { return }
        DispatchQueue.main.async {
            if let latest = self.records.first {
                let isSameMetrics = (latest.bpm == bpm && latest.steps == steps)
                let elapsed = Date().timeIntervalSince(latest.timestamp)
                if isSameMetrics && elapsed < 60 {
                    return
                }
            }
            let entry = HealthSampleRecord(id: UUID(), timestamp: Date(), bpm: bpm, steps: steps)
            self.records.insert(entry, at: 0)
            if self.records.count > self.maxRecords {
                self.records = Array(self.records.prefix(self.maxRecords))
            }
            self.save()
        }
    }

    func clearHistory() {
        DispatchQueue.main.async {
            self.records.removeAll()
            self.save()
        }
    }

    static func estimatedDistanceKm(steps: Int) -> Double {
        Double(max(0, steps)) * 0.00072
    }

    static func estimatedCalories(steps: Int) -> Double {
        Double(max(0, steps)) * 0.04
    }

    private func load() {
        guard let data = UserDefaults.standard.data(forKey: storageKey),
              let decoded = try? JSONDecoder().decode([HealthSampleRecord].self, from: data) else {
            records = []
            return
        }
        records = decoded
    }

    private func save() {
        if let data = try? JSONEncoder().encode(records) {
            UserDefaults.standard.set(data, forKey: storageKey)
        }
    }
}

/// Saves Heart Rate & Step metrics from Galaxy Watch 6 either natively via HealthKit
/// (when built with paid Apple Developer entitlement) or via Clipboard / CSV Export / Apple Shortcuts Bridge.
final class HealthSyncHelper {
    static let shared = HealthSyncHelper()

    #if ENABLE_HEALTHKIT
    private let healthStore = HKHealthStore()
    #endif

    func requestAuthorizationIfAvailable() {
        #if ENABLE_HEALTHKIT
        guard HKHealthStore.isHealthDataAvailable(),
              let hrType = HKObjectType.quantityType(forIdentifier: .heartRate),
              let stepType = HKObjectType.quantityType(forIdentifier: .stepCount) else { return }
        healthStore.requestAuthorization(toShare: [hrType, stepType], read: nil) { _, _ in }
        #endif
    }

    func saveMetrics(heartRateBpm: Int, steps: Int) {
        #if ENABLE_HEALTHKIT
        guard HKHealthStore.isHealthDataAvailable() else { return }
        let now = Date()
        if heartRateBpm > 0, let hrType = HKQuantityType.quantityType(forIdentifier: .heartRate) {
            let unit = HKUnit.count().unitDivided(by: .minute())
            let sample = HKQuantitySample(type: hrType, quantity: HKQuantity(unit: unit, doubleValue: Double(heartRateBpm)), start: now, end: now)
            healthStore.save(sample) { _, _ in }
        }
        if steps > 0, let stepType = HKQuantityType.quantityType(forIdentifier: .stepCount) {
            let sample = HKQuantitySample(type: stepType, quantity: HKQuantity(unit: .count(), doubleValue: Double(steps)), start: now.addingTimeInterval(-60), end: now)
            healthStore.save(sample) { _, _ in }
        }
        #endif
    }

    func formatSummaryText(bpm: Int, steps: Int) -> String {
        let df = DateFormatter()
        df.dateFormat = "dd/MM/yyyy HH:mm:ss"
        let km = String(format: "%.2f", HealthHistoryStore.estimatedDistanceKm(steps: steps))
        let kcal = Int(HealthHistoryStore.estimatedCalories(steps: steps).rounded())
        return """
        Watch6 iOS Bridge - Báo cáo Sức khỏe
        Thời gian: \(df.string(from: Date()))
        Nhịp tim: \(bpm) bpm
        Bước chân: \(steps) bước
        Quãng đường ước tính: \(km) km
        Năng lượng tiêu thụ: \(kcal) kcal
        """
    }

    func exportCsvText(records: [HealthSampleRecord], currentBpm: Int, currentSteps: Int) -> String {
        let df = ISO8601DateFormatter()
        var lines = ["timestamp,heart_rate_bpm,steps,distance_km,calories_kcal"]
        let source = records.isEmpty
            ? [HealthSampleRecord(id: UUID(), timestamp: Date(), bpm: currentBpm, steps: currentSteps)]
            : records
        for rec in source {
            let km = String(format: "%.2f", HealthHistoryStore.estimatedDistanceKm(steps: rec.steps))
            let kcal = String(format: "%.0f", HealthHistoryStore.estimatedCalories(steps: rec.steps))
            lines.append("\(df.string(from: rec.timestamp)),\(rec.bpm),\(rec.steps),\(km),\(kcal)")
        }
        return lines.joined(separator: "\n")
    }

    func copyHealthSummaryToClipboard(bpm: Int, steps: Int) {
        UIPasteboard.general.string = formatSummaryText(bpm: bpm, steps: steps)
    }

    func openShortcutsAppToCreate() {
        UIPasteboard.general.string = "Watch6Health"
        DispatchQueue.main.async {
            if let createUrl = URL(string: "shortcuts://create-shortcut") {
                UIApplication.shared.open(createUrl, options: [:]) { success in
                    if !success, let homeUrl = URL(string: "shortcuts://") {
                        UIApplication.shared.open(homeUrl)
                    }
                }
            } else if let homeUrl = URL(string: "shortcuts://") {
                UIApplication.shared.open(homeUrl)
            }
        }
    }

    func runWatch6HealthShortcut(heartRateBpm: Int, steps: Int) {
        let payload = "{\"bpm\":\(heartRateBpm),\"steps\":\(steps)}"
        UIPasteboard.general.string = payload
        guard let url = URL(string: "shortcuts://run-shortcut?name=Watch6Health&input=clipboard") else {
            return
        }
        DispatchQueue.main.async {
            UIApplication.shared.open(url)
        }
    }
}
