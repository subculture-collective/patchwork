import SwiftUI

/// Writes a request or an offer as a draft on this phone. Publishing it is #265.
struct PostingView: View {
    @State private var composer: PostComposer
    @Environment(\.scenePhase) private var scenePhase
    @AccessibilityFocusState private var resultFocused: Bool

    init(member: Member) {
        _composer = State(initialValue: PostComposer(did: member.did, drafts: .onThisPhone, geography: {
            try PublicGeography(directory: Bundle.main.resourceURL ?? Bundle.main.bundleURL)
        }))
    }

    var body: some View {
        List {
            Section {
                Text("posting.notPublished").accessibilityIdentifier("posting.notPublished")
                if composer.restored { Text("posting.restored").accessibilityIdentifier("posting.restored") }
                if composer.saveFailed { Text("posting.saveFailed").accessibilityIdentifier("posting.saveFailed") }
            }
            switch composer.phase {
            case .loading:
                ProgressView("posting.loading").accessibilityIdentifier("posting.loading")
            case .unreadable:
                Section {
                    Text("posting.unreadable").accessibilityIdentifier("posting.unreadable")
                    Button("posting.retry") { composer.resume() }.accessibilityIdentifier("posting.retry")
                }
                deletion
            case .writing:
                publicFields
                privateFields
                review
                deletion
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("posting.title"))
        .navigationBarTitleDisplayMode(.inline)
        // Keeps the text out of the picture that iOS takes for the app switcher.
        .overlay {
            if scenePhase != .active { Color(.systemBackground).ignoresSafeArea() }
        }
        .task { await composer.open() }
        .onChange(of: composer.draft) { composer.changed() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { composer.resume() } else { composer.save() }
        }
        .onDisappear { composer.save() }
    }

    private var isOffer: Bool { composer.draft.kind == .offer }

    @ViewBuilder private var publicFields: some View {
        Section {
            Picker("posting.type", selection: $composer.draft.kind) {
                Text("posting.typeRequest").accessibilityIdentifier("posting.request").tag(PostKind.request)
                Text("posting.typeOffer").accessibilityIdentifier("posting.offer").tag(PostKind.offer)
            }
            .pickerStyle(.inline)
        } footer: {
            Text(copy(request: "posting.requestAbout", offer: "posting.offerAbout"))
        }
        Section {
            field(copy(request: "posting.requestZip", offer: "posting.offerZip"), text: $composer.draft.postalCode)
                .keyboardType(.numbersAndPunctuation)
                .autocorrectionDisabled()
                .accessibilityIdentifier("posting.zip")
            if let area = composer.area, area.isSmall {
                Text("posting.smallZip").accessibilityIdentifier("posting.smallZip")
                Toggle("posting.showCounty \(area.county) \(area.state)", isOn: $composer.draft.countyInstead)
                    .accessibilityIdentifier("posting.county")
                Text("posting.previousPublication").font(.footnote)
            }
        } footer: {
            Text(copy(request: "posting.requestZipHelp", offer: "posting.offerZipHelp"))
        }
        Section {
            field("posting.fieldTitle", text: $composer.draft.title)
                .accessibilityIdentifier("posting.fieldTitle")
            field("posting.fieldDescription", text: $composer.draft.details, axis: .vertical)
                .accessibilityIdentifier("posting.fieldDescription")
            Picker("posting.category", selection: $composer.draft.category) {
                ForEach(AidCategory.allCases, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.category($0.rawValue))).tag($0)
                }
            }
            .accessibilityIdentifier("posting.category")
            if !isOffer {
                Picker("posting.urgency", selection: $composer.draft.urgency) {
                    ForEach(1...5, id: \.self) { Text($0, format: .number).tag($0) }
                }
                .accessibilityIdentifier("posting.urgency")
                Text("posting.urgencyHint").font(.footnote)
            }
        }
    }

    private var privateFields: some View {
        Section {
            field("posting.tags", text: $composer.draft.tagsText)
                .accessibilityIdentifier("posting.tags")
            TimeField(title: "posting.start", identifier: "posting.start", value: $composer.draft.startAt, suggested: Date())
            TimeField(title: "posting.end", identifier: "posting.end", value: $composer.draft.endAt,
                      suggested: (LocalTime.date(composer.draft.startAt, in: .current) ?? Date()).addingTimeInterval(3600))
        } footer: {
            Text("posting.notSent")
        }
    }

    private var review: some View {
        Section {
            Text(copy(request: "posting.requestPublic", offer: "posting.offerPublic"))
            Text("posting.neverPublic")
            Button("posting.check") {
                composer.check()
                // After the result is on the screen.
                Task { resultFocused = true }
            }
            .accessibilityIdentifier("posting.check")
            if let issues = composer.issues {
                VStack(alignment: .leading, spacing: 8) {
                    if issues.isEmpty { Text("posting.nothingMissing") } else { Text("posting.fix") }
                    ForEach(issues, id: \.self) { Text(Self.message(for: $0)).foregroundStyle(.red) }
                }
                .accessibilityElement(children: .combine)
                .accessibilityFocused($resultFocused)
                .accessibilityIdentifier("posting.result")
            }
        } header: {
            Text("posting.beforePublishing")
        }
    }

    private var deletion: some View {
        Section {
            if composer.deleteFailed { Text("posting.deleteFailed").accessibilityIdentifier("posting.deleteFailed") }
            Button("posting.delete", role: .destructive) { composer.delete() }
                .disabled(composer.phase == .writing && composer.draft == PostingDraft())
                .accessibilityIdentifier("posting.delete")
        } footer: {
            Text("posting.kept")
        }
    }

    private func copy(request: LocalizedStringKey, offer: LocalizedStringKey) -> LocalizedStringKey {
        isOffer ? offer : request
    }

    /// The label stays visible after something is typed, and wraps at large text sizes.
    private func field(_ title: LocalizedStringKey, text: Binding<String>, axis: Axis = .horizontal) -> some View {
        VStack(alignment: .leading) {
            Text(title).font(.subheadline).foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(title, text: text, prompt: Text(verbatim: ""), axis: axis)
                .lineLimit(axis == .vertical ? 4...12 : 1...1)
        }
    }

    private static func message(for issue: PostingIssue) -> LocalizedStringKey {
        switch issue {
        case .title: "posting.issueTitle"
        case .details: "posting.issueDescription"
        case .location: "posting.issueLocation"
        case .unsupportedZIP: "posting.issueZip"
        case .timeOrder: "posting.issueTime"
        }
    }
}

/// An optional date and time.
private struct TimeField: View {
    let title: LocalizedStringKey
    let identifier: String
    @Binding var value: String
    let suggested: Date

    var body: some View {
        if let date = LocalTime.date(value, in: .current) {
            DatePicker(title, selection: Binding { date } set: { value = LocalTime.text($0, in: .current) })
                .accessibilityIdentifier(identifier)
            Button("posting.timeClear") { value = "" }
                .accessibilityIdentifier(identifier + ".clear")
        } else {
            Button { value = LocalTime.text(suggested, in: .current) } label: {
                VStack(alignment: .leading) {
                    Text(title).foregroundStyle(.primary)
                    Text("posting.timeUnset")
                }
            }
            .accessibilityIdentifier(identifier)
        }
    }
}
