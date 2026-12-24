import SwiftUI

/// One reported thing: what is known, every action with a reason, and the audit trail.
struct CaseView: View {
    @State private var model: CaseModel
    private let gate: UnlockGate
    @Environment(\.locale) private var locale

    init(_ item: ModerationCase, queue: ModerationModel) {
        gate = queue.gate
        _model = State(initialValue: CaseModel(item, api: queue.api, gate: queue.gate) { [weak queue] in queue?.deny() })
    }

    var body: some View {
        ScrollViewReader { list in
            List {
                Section {
                    Button("moderation.lookAgain") { Task { await model.read() } }
                        .disabled(model.work != nil)
                        .accessibilityIdentifier("moderation.look")
                        .id("top")
                }
                ReviewOutcome(reading: model.work == .reading, sending: model.work == .sending, notice: model.notice,
                              refusal: model.refusal?.reviewWords, waiting: model.waiting, failure: model.failure,
                              sendAgain: model.resend ? { Task { await model.sendAgain(unlock: unlock) } } : nil,
                              canSendAgain: model.canSendAgain) {
                    if let other = model.other { Entry(entry: other) }
                }
                if let item = model.item {
                    CaseDetails(item: item)
                } else {
                    Text("moderation.caseGone").accessibilityIdentifier("moderation.gone")
                }
                if let item = model.item { Decide(model: model, item: item, gate: gate) }
                Audit(model: model)
            }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("moderation.case")
            .navigationBarTitleDisplayMode(.inline)
            // Leaving now would lose what the answer says.
            .navigationBarBackButtonHidden(model.work == .sending)
            .coveredInAppSwitcher()
            .task { if model.audit == nil { await model.read() } }
            .onDisappear { model.cancel() }
            .sheet(isPresented: Binding { model.asking != nil } set: { if !$0 { model.cancel() } }) {
                CaseQuestion(model: model) { Task { await model.confirm(unlock: unlock) } }
                    .environment(\.locale, locale)
            }
            .onChange(of: model.notice) { _, notice in show(notice?.words, list) }
            .onChange(of: model.waiting) { _, waiting in show(waiting, list) }
            .onChange(of: model.failure?.code) { announce(model.failure?.reviewWords, locale) }
        }
    }

    /// What became of a decision is at the top, and the person was further down.
    private func show(_ words: String?, _ list: ScrollViewProxy) {
        guard words != nil else { return }
        list.showTop()
        announce(words, locale)
    }

    private var unlock: String { reviewWords("moderation.unlockReason", locale) }
}

private struct CaseDetails: View {
    let item: ModerationCase

    var body: some View {
        Section {
            CaseName(item: item).accessibilityIdentifier("moderation.name")
            if item.newEvidence { Text("moderation.newEvidence").bold() }
            Fact("moderation.priority", words: item.priority.words)
            Fact("moderation.type", words: item.kind.words)
            Fact("moderation.status", words: item.state.status.words)
            Fact("moderation.mark", words: item.state.mark.words).accessibilityIdentifier("moderation.mark")
            Fact("moderation.appeal", words: item.state.appeal.words)
            Fact("moderation.origin", words: item.origin.words)
            if !item.reasons.isEmpty {
                Fact("moderation.reasons", verbatim: item.reasons.joined(separator: ", "))
            }
            Fact("moderation.subject", verbatim: item.uri)
            Fact("moderation.reports", verbatim: item.reports.formatted())
            TimeFact(name: "moderation.requested", time: item.requestedAt)
            TimeFact(name: "moderation.updated", time: item.updatedAt)
        }
    }
}

private struct Decide: View {
    let model: CaseModel
    let item: ModerationCase
    let gate: UnlockGate

    var body: some View {
        Section("moderation.actions") {
            if model.notice != .noPasscode { PasscodeHelp(gate: gate) }
            if item.state.known {
                VStack(alignment: .leading) {
                    // Held in memory only: what is written here is private.
                    PostTextField(title: "moderation.reason", identifier: "moderation.reason",
                                  text: Binding { model.reason } set: { model.edit($0) },
                                  axis: .vertical)
                        .disabled(model.work == .sending || model.unanswered != nil)
                    Text("moderation.reasonHelp").font(.footnote).foregroundStyle(.secondary)
                }
                ForEach(item.offered, id: \.self) { action in
                    Button(LocalizedStringKey(action.words)) {
                        closeKeyboard()
                        model.ask(action)
                    }
                        .disabled(!model.canDecide)
                        .accessibilityIdentifier("moderation.action.\(action.rawValue)")
                }
            } else {
                Text("moderation.unknownState").accessibilityIdentifier("moderation.unknownState")
            }
        }
    }
}

private struct CaseQuestion: View {
    let model: CaseModel
    let confirm: () -> Void

    var body: some View {
        if let action = model.asking, let item = model.item {
            ReviewQuestion(title: "moderation.question", yes: LocalizedStringKey(action.words),
                           sending: model.work == .sending, waiting: model.work == .unlocking,
                           cancel: { model.cancel() }, confirm: confirm) {
                Section {
                    CaseName(item: item)
                    Fact("moderation.type", words: item.kind.words)
                    Fact("moderation.subject", verbatim: item.uri)
                }
                Section {
                    Text(LocalizedStringKey(action.words)).font(.headline)
                    Text(LocalizedStringKey(item.effect(of: action))).accessibilityIdentifier("moderation.effect")
                    if let next = item.state.after(action, newEvidence: item.newEvidence) {
                        Changes(before: item.state, after: next)
                    }
                }
                Section {
                    Fact("moderation.reasonGiven", verbatim: model.written)
                    Text("moderation.questionKept")
                }
            }
        }
    }
}

private struct Audit: View {
    let model: CaseModel

    var body: some View {
        Section {
            if let audit = model.audit {
                if audit.isEmpty { Text("moderation.auditEmpty").accessibilityIdentifier("moderation.audit.empty") }
                ForEach(audit) { Entry(entry: $0).accessibilityIdentifier("moderation.entry") }
            } else if model.work == nil {
                Text("moderation.auditUnread")
            }
        } header: {
            Text("moderation.audit")
        } footer: {
            Text("moderation.auditKept")
        }
    }
}

private struct Entry: View {
    let entry: AuditEntry

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringKey(entry.action.words)).font(.headline)
            if entry.actor.hasPrefix("deactivated:") {
                Text("moderation.byClosed")
            } else {
                Text("moderation.by \(entry.actor)")
            }
            TimeFact(name: "moderation.decidedAt", time: entry.at)
            Fact("moderation.reasonGiven", verbatim: entry.reason)
            Changes(before: entry.before, after: entry.after)
        }
        .accessibilityElement(children: .combine)
    }
}

/// Only what differs, in words: from what to what.
private struct Changes: View {
    let before, after: CaseState

    var body: some View {
        if before.status != after.status {
            Change(name: "moderation.status", before: before.status.words, after: after.status.words)
        }
        if before.mark != after.mark {
            Change(name: "moderation.mark", before: before.mark.words, after: after.mark.words)
        }
        if before.appeal != after.appeal {
            Change(name: "moderation.appeal", before: before.appeal.words, after: after.appeal.words)
        }
    }
}

private struct Change: View {
    let name: LocalizedStringKey
    let before, after: String

    var body: some View {
        let old = Text(LocalizedStringKey(before)), new = Text(LocalizedStringKey(after))
        Fact(name, Text("moderation.change \(old) \(new)"))
    }
}
