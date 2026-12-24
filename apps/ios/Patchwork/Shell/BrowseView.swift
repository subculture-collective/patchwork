import SwiftUI

struct BrowseView: View {
    var body: some View {
        NavigationStack {
            List {
                Text("shell.welcome")
                NavigationLink("shell.about") { AboutView() }
                    .accessibilityIdentifier("browse.about")
            }
            .navigationTitle(Text("app.title"))
        }
    }
}
