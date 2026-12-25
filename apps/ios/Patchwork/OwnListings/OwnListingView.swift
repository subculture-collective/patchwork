import SwiftUI

/// The form for a new listing or a change to one, or the question before one is deleted.
struct OwnListingView: View {
    let model: OwnListingModel
    let close: () -> Void
    @State private var asking = false
    @Environment(\.locale) private var locale

    private var adding: Bool { model.task == .add }
    private var deleting: Bool {
        if case .delete = model.task { true } else { false }
    }

    var body: some View {
        NavigationStack {
            Group {
                if let done = model.done {
                    List { Section { Text(words(done)).accessibilityIdentifier("ownListing.done") } }
                } else if deleting {
                    question
                } else {
                    form
                }
            }
            .screenTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { leave }
            }
        }
        .coveredInAppSwitcher(model.dirty)
        .task { await model.load() }
        .alert(Text("ownListings.discardTitle"), isPresented: $asking) {
            Button("ownListings.discard", role: .destructive, action: close)
            Button("ownListings.keepEditing", role: .cancel) {}
        } message: {
            Text(discardWords)
        }
    }

    private var title: String.LocalizationValue {
        switch model.task {
        case .add: "ownListings.add"
        case .edit: "ownListings.edit"
        case .delete: "ownListings.delete"
        }
    }

    private var discardWords: LocalizedStringKey {
        if !adding { return "ownListings.discardEdit" }
        return model.unconfirmed ? "ownListings.discardUnconfirmed" : "ownListings.discardAdd"
    }

    private var leave: some View {
        let keeps = deleting && model.done == nil
        let title: LocalizedStringKey = keeps ? "ownListings.keep"
            : model.dirty ? "ownListings.cancel" : "ownListings.close"
        return Button(title) {
            closeKeyboard()
            if model.dirty { asking = true } else { close() }
        }
        // A change that was sent is answered before the form can be left.
        .disabled(model.sending)
        .accessibilityIdentifier("ownListing.close")
    }

    private var form: some View {
        let ready = adding || model.current != nil
        return Form {
            if let failure = model.loadFailure {
                Section {
                    Text(LocalizedStringKey(failure)).accessibilityIdentifier("ownListing.error")
                    Button("ownListings.retry") { Task { await model.load() } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("ownListing.retry")
                }
            }
            if ready {
                if adding {
                    Section { Text("ownListings.publicNote").accessibilityIdentifier("ownListing.public") }
                }
                Group {
                    Section {
                        field(.name)
                        choice(.category, of: OwnListingForm.categories)
                        field(.area)
                    }
                    Section {
                        Text("ownListings.contactHelp").font(.footnote)
                        field(.website)
                        field(.phone)
                    }
                    Section {
                        Text("ownListings.locationHelp").font(.footnote)
                            .accessibilityIdentifier("ownListing.locationHelp")
                        if model.fromSearch {
                            Text("ownListings.fromSearch").font(.footnote)
                                .accessibilityIdentifier("ownListing.fromSearch")
                        }
                        field(.latitude)
                        field(.longitude)
                        field(.precision)
                    }
                    Section {
                        field(.hours)
                        field(.eligibility)
                        choice(.status, of: OwnListingForm.statuses)
                    }
                }
                .disabled(model.sending)
            }
            // Next to the button, where the person is looking when an answer arrives.
            Section {
                if model.busy { ProgressView { Text(busyWords) } }
                notice
                if model.unconfirmed && !model.busy {
                    let text: LocalizedStringKey = adding
                        ? "ownListings.unconfirmedPublish" : "ownListings.unconfirmedSave"
                    Text(text).accessibilityIdentifier("ownListing.unconfirmed")
                }
                if ready {
                    let title: LocalizedStringKey = adding ? "ownListings.publish" : "ownListings.save"
                    Button(title) { send { await model.submit() } }
                        .disabled(model.busy || model.stuck)
                        .accessibilityIdentifier("ownListing.submit")
                }
            }
        }
        .scrollDismissesKeyboard(.immediately)
    }

    private var question: some View {
        List {
            Section {
                Text("ownListings.deleteTitle").font(.headline).accessibilityAddTraits(.isHeader)
                if model.busy { ProgressView { Text("ownListings.deleting") } }
                notice
                if model.unconfirmed && !model.busy {
                    Text("ownListings.unconfirmedDelete").accessibilityIdentifier("ownListing.unconfirmed")
                }
                Button("ownListings.delete", role: .destructive) { send { await model.confirmDelete() } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("ownListing.confirmDelete")
            }
        }
    }

    @ViewBuilder private var notice: some View {
        if let notice = model.notice {
            Text(LocalizedStringKey(notice)).accessibilityIdentifier("ownListing.notice")
        }
    }

    private var busyWords: LocalizedStringKey {
        if !model.sending { return "ownListings.loading" }
        return adding ? "ownListings.publishing" : "ownListings.saving"
    }

    private func words(_ done: OwnDone) -> LocalizedStringKey {
        switch done {
        case .published: "ownListings.published"
        case .saved: "ownListings.saved"
        case .deleted: "ownListings.deleted"
        }
    }

    private func send(_ change: @escaping () async -> Void) {
        closeKeyboard()
        Task {
            await change()
            // The answer can be out of VoiceOver's way.
            let key: String? = switch model.done {
            case .published: "ownListings.published"
            case .saved: "ownListings.saved"
            case .deleted: "ownListings.deleted"
            case nil: model.notice
            }
            guard let key else { return }
            let words = LocalizedStringResource(String.LocalizationValue(key), locale: locale)
            AccessibilityNotification.Announcement(String(localized: words)).post()
        }
    }

    private func binding(_ field: OwnField) -> Binding<String> {
        Binding { model.draft[field] ?? "" } set: { model.change(field, $0) }
    }

    private func field(_ field: OwnField) -> some View {
        let long = field == .hours || field == .eligibility
        let exact = field != .name && field != .area && !long
        return VStack(alignment: .leading, spacing: 4) {
            PostTextField(title: field.label, identifier: "ownListing.\(field.rawValue)", text: binding(field),
                          axis: long ? .vertical : .horizontal)
                .keyboardType(keyboard(field))
                .textInputAutocapitalization(exact ? .never : .sentences)
                .autocorrectionDisabled(exact)
            if let problem = model.problems[field] {
                message(problem, field).font(.footnote).foregroundStyle(.red)
            }
            published(field)
        }
    }

    private func keyboard(_ field: OwnField) -> UIKeyboardType {
        switch field {
        case .website: .URL
        case .phone: .phonePad
        // These have the minus sign.
        case .latitude, .longitude: .numbersAndPunctuation
        case .precision: .decimalPad
        default: .default
        }
    }

    /// A menu, and under it what is published when that differs.
    @ViewBuilder private func choice(_ field: OwnField, of values: [String]) -> some View {
        Picker(field.label, selection: binding(field)) {
            ForEach(values, id: \.self) { shown(field, $0).tag($0) }
        }
        .accessibilityIdentifier("ownListing.\(field.rawValue)")
        published(field)
    }

    @ViewBuilder private func published(_ field: OwnField) -> some View {
        if let theirs = model.published?[field], theirs != model.draft[field] {
            Text("ownListings.publishedNow \(shown(field, theirs))")
                .font(.footnote)
                .accessibilityIdentifier("ownListing.\(field.rawValue).published")
        }
    }

    /// The words for a field's value. A category and a status are stored as the server's words for them.
    private func shown(_ field: OwnField, _ value: String) -> Text {
        switch field {
        case .category: Text(LocalizedStringKey(DiscoveryCopy.category(value)))
        case .status: Text(status(value))
        default: value.isEmpty ? Text("ownListings.nothing") : Text(verbatim: value)
        }
    }

    private func status(_ value: String) -> LocalizedStringKey {
        switch value {
        case "open": "ownListings.statusOpen"
        case "limited": "ownListings.statusLimited"
        case "closed": "ownListings.statusClosed"
        default: "ownListings.statusUnknown"
        }
    }

    private func message(_ problem: OwnProblem, _ field: OwnField) -> Text {
        switch problem {
        case .missing: Text("ownListings.missing")
        case .tooLong: Text("ownListings.tooLong \(field.limit ?? 0)")
        case .notALink: Text("ownListings.notALink")
        case .noContact: Text("ownListings.contactHelp")
        case .phoneLength:
            Text("ownListings.length \(OwnListingForm.phoneLength.lowerBound) \(OwnListingForm.phoneLength.upperBound)")
        case .latitude: Text("ownListings.latitudeRange")
        case .longitude: Text("ownListings.longitudeRange")
        case .precision: Text("ownListings.precisionRange")
        }
    }
}

extension OwnField {
    var label: LocalizedStringKey {
        switch self {
        case .name: "ownListings.name"
        case .category: "ownListings.category"
        case .area: "ownListings.area"
        case .website: "ownListings.website"
        case .phone: "ownListings.phone"
        case .latitude: "ownListings.latitude"
        case .longitude: "ownListings.longitude"
        case .precision: "ownListings.precision"
        case .hours: "ownListings.hours"
        case .eligibility: "ownListings.eligibility"
        case .status: "ownListings.status"
        }
    }
}
