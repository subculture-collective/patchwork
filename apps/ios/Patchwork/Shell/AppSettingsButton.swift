import SwiftUI

/// Opens this app's page in Settings, and nothing else. It takes nothing, so that the exact-location screen, which
/// uses it, has no way to open an address.
struct AppSettingsButton: View {
    @Environment(\.openURL) private var openURL

    var body: some View {
        Button("filters.openSettings") {
            if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
        }
    }
}
