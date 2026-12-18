import Foundation
import UIKit
#if ENABLE_HEALTHKIT
import HealthKit
#endif

/// Saves Heart Rate & Step metrics from Galaxy Watch 6 either natively via HealthKit
/// (when built with paid Apple Developer entitlement) or via Apple Shortcuts URL Bridge
/// (works with Free Apple ID sideloading via Sideloadly).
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

    func openShortcutsHealthBridge(heartRateBpm: Int, steps: Int) {
        let payload = "{\"bpm\":\(heartRateBpm),\"steps\":\(steps)}"
        guard let encoded = payload.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
              let url = URL(string: "shortcuts://run-shortcut?name=Watch6Health&input=text&text=\(encoded)") else {
            return
        }
        DispatchQueue.main.async {
            UIApplication.shared.open(url)
        }
    }
}
