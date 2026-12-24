import SwiftUI

/// Writes a request or an offer, keeps it as a draft on this phone, and publishes it.
struct PostingView: View {
    @State private var composer: PostComposer
    @Environment(\.scenePhase) private var scenePhase
    @Environment(ServiceMonitor.self) private var service
    @AccessibilityFocusState private var resultFocused: Bool
    @AccessibilityFocusState private var outcomeFocused: Bool

    /// `starting` is a post begun from a listing. It does not replace a draft without asking.
    init(member: Member, starting: PostingDraft? = nil) {
        _composer = State(initialValue: PostComposer(
            did: member.did, posts: PostsAPI(api: member.api, did: member.did), drafts: .onThisPhone,
            geography: { try PublicGeography(directory: Bundle.main.resourceURL ?? Bundle.main.bundleURL) },
            starting: starting))
    }

    var body: some View {
        List {
            if let offered = composer.offered {
                Section {
                    Text("posting.offered").accessibilityIdentifier("posting.offered")
                    Text(offered.title)
                    Button("posting.keepDraft") { composer.answerOffered(replace: false) }
                        .accessibilityIdentifier("posting.keepDraft")
                    Button("posting.replaceDraft") { composer.answerOffered(replace: true) }
                        .accessibilityIdentifier("posting.replaceDraft")
                }
            }
            Section {
                Text("posting.kept").accessibilityIdentifier("posting.kept")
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
                Group {
                    Section {
                        Picker("posting.type", selection: $composer.draft.kind) {
                            Text("posting.typeRequest").accessibilityIdentifier("posting.request").tag(PostKind.request)
                            Text("posting.typeOffer").accessibilityIdentifier("posting.offer").tag(PostKind.offer)
                        }
                        .pickerStyle(.inline)
                    } footer: {
                        Text(copy(request: "posting.requestAbout", offer: "posting.offerAbout"))
                    }
                    PostFields(draft: $composer.draft, area: composer.area)
                    privateFields
                }
                .disabled(composer.publishing)
                review
                publication
                deletion
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("posting.title"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        .task { await composer.open() }
        .onChange(of: composer.draft) { composer.changed() }
        .onChange(of: composer.publishing) { _, publishing in
            // After the outcome is on the screen.
            if !publishing { Task { outcomeFocused = true } }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { composer.resume() } else { composer.save() }
        }
        // Another screen may have changed or published the draft since this one was last shown.
        .onAppear { composer.resume() }
        .onDisappear { composer.save() }
    }

    private var isOffer: Bool { composer.draft.kind == .offer }

    private var privateFields: some View {
        Section {
            PostTextField(title: "posting.tags", identifier: "posting.tags", text: $composer.draft.tagsText)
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
            .disabled(composer.publishing)
            .accessibilityIdentifier("posting.check")
            if let issues = composer.issues {
                PostIssues(issues: issues)
                    .accessibilityFocused($resultFocused)
                    .accessibilityIdentifier("posting.result")
            }
        } header: {
            Text("posting.beforePublishing")
        }
    }

    private var publication: some View {
        Section {
            if service.paused { Text("safety.postingPaused").accessibilityIdentifier("posting.paused") }
            if composer.published || composer.unconfirmed || composer.refusal != nil {
                VStack(alignment: .leading, spacing: 8) {
                    if composer.published { Text("posting.published") }
                    if let refusal = composer.refusal { Text(PostCopy.refusal(refusal)).foregroundStyle(.red) }
                    if composer.unconfirmed { Text("posting.unconfirmed") }
                }
                .accessibilityElement(children: .combine)
                .accessibilityFocused($outcomeFocused)
                .accessibilityIdentifier("posting.outcome")
            }
            Button {
                composer.publish()
                if composer.issues != nil { Task { resultFocused = true } }
            } label: {
                Text(composer.publishing ? "posting.publishing"
                     : copy(request: "posting.publishRequest", offer: "posting.publishOffer"))
            }
            .disabled(composer.publishing || composer.offered != nil || service.paused)
            .accessibilityIdentifier("posting.publish")
            Text("attachments.afterPublishing").font(.footnote)
        } footer: {
            Text("posting.onlineOnly")
        }
    }

    private var deletion: some View {
        Section {
            if composer.deleteFailed { Text("posting.deleteFailed").accessibilityIdentifier("posting.deleteFailed") }
            Button("posting.delete", role: .destructive) { composer.delete() }
                .disabled(composer.publishing || composer.phase == .writing && composer.draft == PostingDraft())
                .accessibilityIdentifier("posting.delete")
        }
    }

    private func copy(request: LocalizedStringKey, offer: LocalizedStringKey) -> LocalizedStringKey {
        isOffer ? offer : request
    }
}

/// What a public post says: its area and text. The composer and the edit of a published post share it.
struct PostFields: View {
    @Binding var draft: PostingDraft
    let area: PostalArea?

    var body: some View {
        Section {
            PostTextField(title: draft.kind == .offer ? "posting.offerZip" : "posting.requestZip", identifier: "posting.zip",
                          text: $draft.postalCode)
                .keyboardType(.numbersAndPunctuation)
                .autocorrectionDisabled()
            if let area, area.isSmall {
                Text("posting.smallZip").accessibilityIdentifier("posting.smallZip")
                Toggle("posting.showCounty \(area.county) \(area.state)", isOn: $draft.countyInstead)
                    .accessibilityIdentifier("posting.county")
                Text("posting.previousPublication").font(.footnote)
            }
        } footer: {
            Text(draft.kind == .offer ? "posting.offerZipHelp" : "posting.requestZipHelp")
        }
        Section {
            PostTextField(title: "posting.fieldTitle", identifier: "posting.fieldTitle", text: $draft.title)
            PostTextField(title: "posting.fieldDescription", identifier: "posting.fieldDescription", text: $draft.details,
                          axis: .vertical)
            Picker("posting.category", selection: $draft.category) {
                ForEach(AidCategory.allCases, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.category($0.rawValue))).tag($0)
                }
            }
            .accessibilityIdentifier("posting.category")
            if draft.kind != .offer {
                Picker("posting.urgency", selection: $draft.urgency) {
                    ForEach(1...5, id: \.self) { Text($0, format: .number).tag($0) }
                }
                .accessibilityIdentifier("posting.urgency")
                Text("posting.urgencyHint").font(.footnote)
            }
        }
    }
}

/// What is still missing, or that nothing is.
struct PostIssues: View {
    let issues: [PostingIssue]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if issues.isEmpty { Text("posting.nothingMissing") } else { Text("posting.fix") }
            ForEach(issues, id: \.self) { Text(PostCopy.issue($0)).foregroundStyle(.red) }
        }
        .accessibilityElement(children: .combine)
    }
}

extension View {
    /// Keeps what was typed out of the picture that iOS takes for the app switcher. Unless `typed` is false, a link or
    /// notification also asks before it takes the person away from here.
    func coveredInAppSwitcher(_ covered: Bool = true, typed: Bool = true) -> some View {
        modifier(AppSwitcherCover(covered: covered)).modifier(HoldsWriting(typed: covered && typed))
    }
}

private struct AppSwitcherCover: ViewModifier {
    let covered: Bool
    @Environment(\.scenePhase) private var scenePhase

    func body(content: Content) -> some View {
        content.overlay {
            if covered && scenePhase != .active { Color(.systemBackground).ignoresSafeArea() }
        }
    }
}

/// The label stays visible after something is typed, and wraps at large text sizes.
struct PostTextField: View {
    let title: LocalizedStringKey
    /// Belongs to the field alone. On the whole view it would also name the label, which cannot be tapped.
    let identifier: String
    @Binding var text: String
    var axis: Axis = .horizontal

    var body: some View {
        VStack(alignment: .leading) {
            Text(title).font(.subheadline).foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(title, text: $text, prompt: Text(verbatim: ""), axis: axis)
                .lineLimit(axis == .vertical ? 4...12 : 1...1)
                .accessibilityIdentifier(identifier)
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
