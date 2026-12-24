import SwiftUI

struct AboutView: View {
    private let configuration = AppConfiguration.current

    var body: some View {
        List {
            Text("shell.purpose")
            // The environment and version are build values, the same in every language.
            LabeledContent("shell.environment", value: configuration.environment)
            LabeledContent("shell.version", value: configuration.version)
            NavigationLink("licenses.title") { LicensesView() }.accessibilityIdentifier("about.licenses")
        }
        .navigationTitle(Text("shell.about"))
        .accessibilityIdentifier("about.content")
    }
}
