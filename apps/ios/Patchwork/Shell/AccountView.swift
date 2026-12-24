import SwiftUI

struct AccountView: View {
    var body: some View {
        NavigationStack {
            List {
                Text("account.signInUnavailable")
                    .accessibilityIdentifier("account.unavailable")
            }
            .navigationTitle(Text("account.title"))
        }
    }
}
