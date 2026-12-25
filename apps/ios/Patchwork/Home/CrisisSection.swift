import SwiftUI

/// National phone lines for needs a directory cannot meet in time. They are part of the app, so they
/// need no account, network or loading. A press only opens the phone; the person places the call.
struct CrisisSection: View {
    /// What each of `HomeLinks.crisisNumbers` is for, in the same order.
    private static let help: [LocalizedStringKey] = ["home.help911", "home.help988", "home.help211"]
    private static let lines = Array(zip(HomeLinks.crisisNumbers, help))

    @Environment(\.openURL) private var openURL
    /// The number to dial by hand, on a phone that cannot open it.
    @State private var unopened: String?

    var body: some View {
        Section {
            ForEach(Self.lines, id: \.0) { number, help in
                Button {
                    guard let url = URL(string: HomeLinks.call(number)) else { return }
                    openURL(url) { unopened = $0 ? nil : number }
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("listing.call \(number)").font(.headline)
                        Text(help).foregroundStyle(Color.primary)
                    }
                }
                .accessibilityIdentifier("crisis.\(number)")
            }
            if let unopened {
                Text("listing.unopened \(unopened)").textSelection(.enabled)
                    .accessibilityIdentifier("crisis.unopened")
            }
        } header: {
            Text("home.urgentHeading")
        }
    }
}
