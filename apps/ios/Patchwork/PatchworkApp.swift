import SwiftUI

@main
struct PatchworkApp: App {
    var body: some Scene {
        WindowGroup {
            if let base = UserDefaults.standard.string(forKey: "spikeMap") { SpikeMapScreen(base: base) } else { ShellView() }
        }
    }
}
