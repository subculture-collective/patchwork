import SwiftUI

/// The form for one listing's public facts.
struct ListingEditorView: View {
    let model: ListingEditorModel
    let close: () -> Void
    /// What would drop the person's text, and so is asked about first.
    @State private var asking: Discard?
    @Environment(\.locale) private var locale

    private enum Discard { case close, reload }

    var body: some View {
        NavigationStack {
            Form {
                if let failure = model.loadFailure {
                    Section {
                        Text(LocalizedStringKey(failure)).accessibilityIdentifier("listingEditor.error")
                        Button("listingEditor.retry") { Task { await model.load() } }
                            .disabled(model.busy)
                            .accessibilityIdentifier("listingEditor.retry")
                    }
                }
                if model.original != nil {
                    Section {
                        ForEach(ListingField.allCases) { field($0) }
                    }
                    .disabled(model.busy)
                    Section { Text("listingEditor.address").font(.footnote) }
                    if model.conflict { conflict }
                } else if model.loadFailure == nil {
                    ProgressView { Text("listingEditor.loading") }
                }
                // Next to the button, where the person is looking when a save is answered.
                Section {
                    if let notice = model.notice {
                        Text(LocalizedStringKey(notice)).accessibilityIdentifier("listingEditor.notice")
                    }
                    if model.original != nil {
                        let title: LocalizedStringKey = model.busy ? "listingEditor.saving" : "listingEditor.save"
                        Button(title) { save() }
                            .disabled(!model.canSave)
                            .accessibilityIdentifier("listingEditor.save")
                    }
                }
            }
            .scrollDismissesKeyboard(.immediately)
            .navigationTitle(Text("listingEditor.edit"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    let title: LocalizedStringKey = model.dirty ? "listingEditor.cancel" : "listingEditor.close"
                    Button(title) {
                        if model.dirty { asking = .close } else { close() }
                    }
                    // A change that was sent is answered before the editor can be left.
                    .disabled(model.busy && model.original != nil)
                    .accessibilityIdentifier("listingEditor.close")
                }
            }
        }
        .coveredInAppSwitcher(model.dirty)
        .task { await model.load() }
        .alert(Text("listingEditor.discardTitle"), isPresented: confirming, presenting: asking) { what in
            Button("listingEditor.discard", role: .destructive) {
                if what == .close { close() } else { model.takePublished() }
            }
            Button("listingEditor.keepEditing", role: .cancel) {}
        } message: { what in
            let text: LocalizedStringKey = what == .close ? "listingEditor.discardClose" : "listingEditor.discardReload"
            Text(text)
        }
    }

    private var confirming: Binding<Bool> {
        Binding { asking != nil } set: { shown in
            if !shown { asking = nil }
        }
    }

    private func save() {
        Task {
            await model.save()
            // The answer can be out of VoiceOver's way.
            guard let notice = model.conflict ? "listingEditor.conflict" : model.notice else { return }
            let words = String.LocalizationValue(notice)
            AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
                .post()
        }
    }

    private func field(_ field: ListingField) -> some View {
        let value = model.draft[field] ?? ""
        let text = Binding { value } set: { model.edit(field, $0) }
        let problem = field.problem(value)
        let long = field == .hours || field == .requirements
        return VStack(alignment: .leading, spacing: 4) {
            PostTextField(title: label(field), text: text, axis: long ? .vertical : .horizontal)
                .keyboardType(field == .website ? .URL : field == .phone ? .phonePad : .default)
                .textInputAutocapitalization(field == .website ? .never : .sentences)
                .autocorrectionDisabled(field == .website || field == .phone)
                .accessibilityIdentifier("listingEditor.\(field.rawValue)")
            help(field, problem)
                .font(.footnote)
                .foregroundStyle(problem == nil ? Color.secondary : .red)
        }
    }

    private func label(_ field: ListingField) -> LocalizedStringKey {
        switch field {
        case .name: "listingEditor.name"
        case .hours: "listingEditor.hours"
        case .requirements: "listingEditor.requirements"
        case .website: "listingEditor.website"
        case .phone: "listingEditor.phone"
        }
    }

    private func help(_ field: ListingField, _ problem: ListingProblem?) -> Text {
        let limit = field.limit ?? 0
        return switch problem {
        case .missing: Text("listingEditor.missing")
        case .tooLong: Text("listingEditor.tooLong \(limit)")
        case .notALink: Text("listingEditor.notALink")
        case nil:
            if field.limit == nil {
                Text("listingEditor.websiteHelp")
            } else if field.required {
                Text("listingEditor.required \(limit)")
            } else {
                Text("listingEditor.optional \(limit)")
            }
        }
    }

    /// Both versions of every field that differs, and the two ways on. Nothing is sent from here.
    private var conflict: some View {
        Section {
            Text("listingEditor.conflict").font(.headline).accessibilityIdentifier("listingEditor.conflict")
            if let published = model.published {
                if published.details == model.original?.details { Text("listingEditor.conflictOther") }
                ForEach(ListingField.allCases.filter { model.draft[$0] != published.details[$0] }) { field in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(label(field)).font(.subheadline.bold())
                        Text("listingEditor.publishedNow \(shown(published.details[field]))")
                        Text("listingEditor.onForm \(shown(model.draft[field]))")
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("listingEditor.differs.\(field.rawValue)")
                }
                Text("listingEditor.keepHelp").font(.footnote)
                Button("listingEditor.keep") { model.keepChanges() }
                    .accessibilityIdentifier("listingEditor.keep")
                Button("listingEditor.reload", role: .destructive) {
                    if model.reloadLosesText { asking = .reload } else { model.takePublished() }
                }
                .accessibilityIdentifier("listingEditor.reload")
            } else {
                Button("listingEditor.compare") { Task { await model.compare() } }
                    .accessibilityIdentifier("listingEditor.compare")
            }
        }
        .disabled(model.busy)
    }

    private func shown(_ value: String?) -> Text {
        guard let value, !value.isEmpty else { return Text("listingEditor.nothing") }
        return Text(verbatim: value)
    }
}
