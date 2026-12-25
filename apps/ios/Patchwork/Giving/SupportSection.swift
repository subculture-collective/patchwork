import SwiftUI

/// The app's one way to give: the website's page, in the phone's own browser. It names no amount and promises
/// nothing in return.
struct SupportSection: View {
    /// The server says that it takes no gifts now.
    let off: Bool
    @Environment(\.openURL) private var openURL
    /// The address to use by hand, on a phone that cannot open it.
    @State private var unopened: String?

    var body: some View {
        Section("giving.entryTitle") {
            Text("giving.entryUse")
            Text("giving.entryBoundary")
            Text("giving.entryCharity")
            if off {
                Text("giving.unavailable").accessibilityIdentifier("home.give.off")
            } else {
                Button("giving.entryAction") {
                    let url = GivingPages.give(on: AppConfiguration.current.webOrigin)
                    openURL(url) { unopened = $0 ? nil : url.absoluteString }
                }
                .accessibilityIdentifier("home.give")
                if let unopened {
                    Text("listing.unopened \(unopened)").textSelection(.enabled)
                        .accessibilityIdentifier("home.give.unopened")
                }
            }
        }
    }
}
