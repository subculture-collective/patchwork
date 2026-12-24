import SwiftUI

struct SettingsView: View {
    @Binding var language: String
    let languages: [String]

    var body: some View {
        NavigationStack {
            List {
                Picker("settings.language", selection: $language) {
                    Text("settings.languageSystem")
                        .accessibilityIdentifier("language.system")
                        .tag(AppLanguage.system)
                    ForEach(languages, id: \.self) { tag in
                        Text(AppLanguage.name(of: tag))
                            .accessibilityIdentifier("language.\(tag)")
                            .tag(tag)
                    }
                }
                .pickerStyle(.inline)
                NavigationLink("shell.about") { AboutView() }
                    .accessibilityIdentifier("settings.about")
            }
            .navigationTitle(Text("shell.settings"))
        }
    }
}
