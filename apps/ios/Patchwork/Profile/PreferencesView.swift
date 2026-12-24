import SwiftUI

/// The signed-in person's account preferences.
struct PreferencesView: View {
    @State private var model: PreferencesModel

    init(member: Member) {
        _model = State(initialValue: PreferencesModel(api: member.api) {
            UserDefaults.standard.set($0, forKey: AppLanguage.storageKey)
        })
    }

    var body: some View {
        List {
            if let values = model.shown {
                choices(values)
            }
            status
        }
        .navigationTitle(Text("preferences.title"))
        .modifier(AsksBeforeLeaving(unsaved: model.unsaved))
        .task { await model.load() }
    }

    @ViewBuilder private func choices(_ values: AccountPreferences) -> some View {
        Section {
            picker("preferences.audience", binding(values, \.audience), AccountPreferences.audiences) { audienceName($0) }
        }
        .disabled(model.busy)
        Section {
            Picker("preferences.language", selection: language(values)) {
                ForEach(options(AccountPreferences.languages, values.language), id: \.self) { tag in
                    languageName(tag)
                        .accessibilityIdentifier("preferences.language.\(tag)")
                        .tag(tag)
                }
            }
            .pickerStyle(.inline)
        } footer: {
            Text("preferences.languageHelp")
        }
        .disabled(model.busy)
        Section {
            picker("preferences.sharing", binding(values, \.location.sharing), AccountPreferences.sharings) { sharingName($0) }
            Toggle("preferences.noAddress", isOn: binding(values, \.location.noPermanentAddress))
                .accessibilityIdentifier("preferences.noAddress")
        } footer: {
            Text("preferences.preview \(Text(audienceName(values.audience))) \(Text(sharingName(values.location.sharing)))")
        }
        .disabled(model.busy)
    }

    /// Next to the button that causes it, so that it is on screen when it appears.
    private var status: some View {
        Section {
            if let message = model.failureMessage {
                Text(LocalizedStringKey(message)).accessibilityIdentifier("preferences.message")
            }
            if model.saved {
                Text("preferences.saved").accessibilityIdentifier("preferences.saved")
            }
            if model.busy {
                ProgressView {
                    Text(model.shown == nil ? LocalizedStringKey("preferences.loading") : "preferences.saving")
                }
            }
            if model.shown != nil {
                Button("preferences.save") { Task { await model.save() } }
                    .disabled(model.busy || !model.unsaved)
                    .accessibilityIdentifier("preferences.save")
            } else if !model.busy {
                Button("preferences.retry") { Task { await model.load() } }
                    .accessibilityIdentifier("preferences.retry")
            }
        }
    }

    private func picker(_ title: LocalizedStringKey, _ selection: Binding<String>, _ known: [String],
                        name: @escaping (String) -> LocalizedStringKey) -> some View {
        Picker(title, selection: selection) {
            ForEach(options(known, selection.wrappedValue), id: \.self) { value in
                Text(name(value)).tag(value)
            }
        }
        .pickerStyle(.inline)
    }

    /// A value from a newer server stays selected until the person chooses another.
    private func options(_ known: [String], _ current: String) -> [String] {
        known.contains(current) ? known : known + [current]
    }

    /// A language is named in that language, as in Settings.
    private func languageName(_ tag: String) -> Text {
        AccountPreferences.languages.contains(tag) ? Text(AppLanguage.name(of: tag)) : Text("preferences.unknown \(tag)")
    }

    private func audienceName(_ value: String) -> LocalizedStringKey {
        switch value {
        case "public": "preferences.audience.public"
        case "authenticated": "preferences.audience.signedIn"
        case "hidden": "preferences.audience.hidden"
        default: "preferences.unknown \(value)"
        }
    }

    private func sharingName(_ value: String) -> LocalizedStringKey {
        switch value {
        case "approximate": "preferences.sharing.approximate"
        case "hidden": "preferences.sharing.hidden"
        default: "preferences.unknown \(value)"
        }
    }

    private func binding<Value>(_ values: AccountPreferences,
                                _ path: WritableKeyPath<AccountPreferences, Value>) -> Binding<Value> {
        Binding { values[keyPath: path] } set: { value in
            guard var next = model.shown else { return }
            next[keyPath: path] = value
            model.edit(next)
        }
    }

    /// Choosing a language saves it. The selection moves once the server has accepted it.
    private func language(_ values: AccountPreferences) -> Binding<String> {
        Binding { values.language } set: { chosen in Task { await model.choose(language: chosen) } }
    }
}
