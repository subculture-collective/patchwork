import SwiftUI

/// The moderators' queue. It leads to one case, and to the pause.
struct ModerationView: View {
    @State private var model: ModerationModel
    @Environment(NativeAuth.self) private var auth

    init(member: Member) {
        _model = State(initialValue: ModerationModel(api: ModerationAPI(api: member.api),
                                                     gate: UnlockGate(lock: PhoneLock.standard())))
    }

    var body: some View {
        let moderates = auth.state.identity?.moderates == true
        List {
            if model.denied || !moderates {
                Text("moderation.denied").accessibilityIdentifier("moderation.denied")
            } else {
                Section {
                    Text("moderation.intro")
                    Text("moderation.target")
                    Text("outcomes.notEmergency")
                }
                Section {
                    Button("moderation.pauseTitle") { model.page = .pause }
                        .accessibilityIdentifier("moderation.pause")
                    NavigationLink("evidence.title") {
                        EvidenceReviewView(queue: model, me: auth.state.identity?.did ?? "")
                    }
                    .accessibilityIdentifier("evidence.open")
                }
                Filters(model: model)
                Queue(model: model)
            }
        }
        .navigationTitle(Text("moderation.title"))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $model.page) { page in
            switch page {
            case .item(let item): CaseView(item, queue: model)
            case .pause: PauseView(queue: model)
            }
        }
        .coveredInAppSwitcher(typed: false)
        .task { if model.queue == nil { await model.load() } }
        .onChange(of: model.page) { _, page in
            // What was decided there belongs in the list.
            if page == nil { Task { await model.load() } }
        }
        .onChange(of: moderates) { _, moderates in if !moderates { model.deny() } }
        .onChange(of: model.denied) { _, denied in
            // The server took the role away, so the account's screen should not offer this any more.
            if denied { Task { await auth.recheck() } }
        }
    }
}

private struct Filters: View {
    @Bindable var model: ModerationModel

    var body: some View {
        Section {
            WordPicker(title: "moderation.status", choice: $model.filters.status)
                .accessibilityIdentifier("moderation.status")
            WordPicker(title: "moderation.priority", choice: $model.filters.priority)
                .accessibilityIdentifier("moderation.priority")
            WordPicker(title: "moderation.appeal", choice: $model.filters.appeal)
                .accessibilityIdentifier("moderation.appeal")
            WordPicker(title: "moderation.type", choice: $model.filters.kind)
                .accessibilityIdentifier("moderation.type")
        }
    }
}

private struct WordPicker<Word: ModerationWord>: View {
    let title: LocalizedStringKey
    @Binding var choice: Word?

    var body: some View {
        Picker(title, selection: $choice) {
            Text("moderation.all").tag(Word?.none)
            ForEach(Word.choices, id: \.self) { Text(LocalizedStringKey($0.words)).tag(Optional($0)) }
        }
    }
}

private struct Queue: View {
    let model: ModerationModel
    @Environment(\.locale) var locale

    var body: some View {
        Section("moderation.queue") {
            if model.loading { ProgressView { Text("moderation.loading") } }
            if let failure = model.failure {
                Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("moderation.failure")
                if model.queue != nil { Text("moderation.queueOld") }
            }
            Button("moderation.refresh") { Task { await model.load() } }
                .disabled(model.loading)
                .accessibilityIdentifier("moderation.refresh")
            if model.queue != nil {
                let found = model.found
                if found.isEmpty {
                    Text("moderation.empty").accessibilityIdentifier("moderation.empty")
                } else {
                    Text("moderation.count \(found.count)").accessibilityIdentifier("moderation.count")
                }
                ForEach(Array(found.prefix(model.shown).enumerated()), id: \.element.uri) { index, item in
                    Button { model.page = .item(item) } label: { CaseRow(item: item) }
                        .foregroundStyle(Color.primary)
                        .accessibilityIdentifier("moderation.case.\(index)")
                }
                if found.count > model.shown {
                    Button("moderation.more \(found.count - model.shown)") { model.showMore() }
                        .accessibilityIdentifier("moderation.more")
                }
            }
        }
        .onChange(of: model.failure?.code) { announce(model.failure?.reviewWords, locale) }
    }
}

private struct CaseRow: View {
    let item: ModerationCase

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            CaseName(item: item)
            if item.newEvidence { Text("moderation.newEvidence").bold() }
            Fact("moderation.priority", words: item.priority.words)
            Fact("moderation.type", words: item.kind.words)
            Fact("moderation.status", words: item.state.status.words)
            Fact("moderation.mark", words: item.state.mark.words)
            Fact("moderation.appeal", words: item.state.appeal.words)
            if !item.reasons.isEmpty {
                Fact("moderation.reasons", verbatim: item.reasons.joined(separator: ", "))
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// The safe preview's label, as the web console shows it, or that there is none.
struct CaseName: View {
    let item: ModerationCase

    var body: some View {
        Group {
            if let label = item.label { Text(verbatim: label) } else { Text("moderation.unnamed") }
        }
        .font(.headline)
    }
}
