import SwiftUI

@main
struct Watch6CompanionApp: App {
    @StateObject private var bridge = BleCentralBridge()

    var body: some Scene {
        WindowGroup {
            CompanionDashboardView(bridge: bridge)
        }
    }
}
