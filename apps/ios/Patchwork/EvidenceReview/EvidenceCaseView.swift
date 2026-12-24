import SwiftUI

/// One application, appeal or address request: what the server sends about it, and the decisions.
struct EvidenceCaseView: View {
    @State private var model: EvidenceCaseModel
    private let gate: UnlockGate
    @Environment(\.locale) private var locale
    @Environment(\.scenePhase) private var scenePhase

    init(_ ref: EvidenceRef, lists: EvidenceReviewModel) {
        gate = lists.gate
        _model = State(initialValue: EvidenceCaseModel(ref, me: lists.me, api: lists.api, gate: lists.gate) {
            [weak lists] in lists?.deny()
        })
    }

    var body: some View {
        ScrollViewReader { list in
            List {
                Section {
                    Button("moderation.lookAgain") { Task { await model.read() } }
                        .disabled(model.work != nil)
                        .accessibilityIdentifier("evidence.look")
                        .id("top")
                }
                Outcome(model: model, unlock: unlock)
                if let item = model.item {
                    Section { Details(item: item) }
                    if model.own {
                        Section { Text("evidence.own").accessibilityIdentifier("evidence.own") }
                    } else if !item.offered.isEmpty {
                        Reason(model: model, item: item, gate: gate)
                    }
                    if case .application(_, let evidence) = item { Evidence(model: model, evidence: evidence) }
                    if !model.own { Decide(model: model, item: item) }
                } else if model.gone {
                    Section { Text("evidence.gone").accessibilityIdentifier("evidence.gone") }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("moderation.case")
            .navigationBarTitleDisplayMode(.inline)
            // Leaving now would lose what the answer says.
            .navigationBarBackButtonHidden(model.work == .sending)
            .coveredInAppSwitcher()
            .task { if model.item == nil, !model.gone { await model.read() } }
            .onDisappear {
                model.cancel()
                model.close()
            }
            .sheet(isPresented: Binding { model.asking != nil } set: { if !$0 { model.cancel() } }) {
                Question(model: model) { Task { await model.confirm(unlock: unlock) } }
                    .environment(\.locale, locale)
            }
            .onChange(of: model.notice) { _, notice in show(notice?.words, list) }
            .onChange(of: model.waiting) { _, waiting in show(waiting, list) }
            .onChange(of: model.failure?.code) { announce(model.failure?.reviewWords, locale) }
        }
        .sheet(item: $model.shown) { OpenFileView(file: $0).environment(\.locale, locale) }
        // A file does not stay in memory while the app is away.
        .onChange(of: scenePhase) { _, phase in if phase == .background { model.close() } }
    }

    /// What became of a decision is at the top, and the person was further down.
    private func show(_ words: String?, _ list: ScrollViewProxy) {
        guard words != nil else { return }
        list.showTop()
        announce(words, locale)
    }

    private var unlock: String { reviewWords("moderation.unlockReason", locale) }
}

/// What became of the decision, before anything else.
private struct Outcome: View {
    let model: EvidenceCaseModel
    let unlock: String

    var body: some View {
        let busy = model.work == .reading || model.work == .sending
        if busy || model.notice != nil || model.waiting != nil || model.failure != nil {
            Section {
                if model.work == .reading { ProgressView { Text("moderation.loading") } }
                if model.work == .sending { ProgressView { Text("moderation.sending") } }
                if let notice = model.notice {
                    Text(LocalizedStringKey(notice.words)).bold().accessibilityIdentifier("evidence.notice")
                }
                if let refusal = model.refusal { Text(LocalizedStringKey(refusal.reviewWords)) }
                if let waiting = model.waiting {
                    Text(LocalizedStringKey(waiting)).bold().accessibilityIdentifier("evidence.unanswered")
                    if model.unanswered?.repeatable == true {
                        Button("moderation.sendAgain") { Task { await model.sendAgain(unlock: unlock) } }
                            .disabled(!model.canSendAgain)
                            .accessibilityIdentifier("evidence.sendAgain")
                    }
                }
                if let failure = model.failure {
                    Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("evidence.failure")
                    if model.item != nil { Text("moderation.caseOld") }
                }
            }
        }
    }
}

private struct Details: View {
    let item: EvidenceCase

    var body: some View {
        switch item {
        case .application(let item, _):
            ApplicationFacts(item: item)
            if let organization = item.organizationId { Fact("evidence.organizationID", verbatim: organization) }
            if item.subject == .resource { Fact("evidence.listing", verbatim: item.subjectRef) }
        case .appeal(let item):
            AppealFacts(item: item)
            Fact("evidence.appealReason", verbatim: item.reason)
            Fact("evidence.applicationID", verbatim: item.applicationId)
            Text("evidence.appealHelp")
        case .address(let item, let address):
            AddressFacts(item: item)
            Fact("evidence.organizationID", verbatim: item.organizationId)
            // Text only: it is not put on a map.
            Fact("verification.street", verbatim: address.streetAddress)
                .accessibilityIdentifier("evidence.street")
            Fact("verification.latitude", verbatim: String(address.latitude))
            Fact("verification.longitude", verbatim: String(address.longitude))
            if item.confidentialFacility {
                Text("evidence.confidential").accessibilityIdentifier("evidence.confidential")
            }
        }
    }
}

/// What the reviewer writes. One reason serves every decision on the screen.
private struct Reason: View {
    let model: EvidenceCaseModel
    let item: EvidenceCase
    let gate: UnlockGate

    var body: some View {
        // The applicant can read what goes with an appeal or an address.
        let title: LocalizedStringKey = switch item {
        case .application: "evidence.reason"
        case .appeal: "evidence.answer"
        case .address: "evidence.shownReason"
        }
        Section {
            if model.notice != .decision(.noPasscode) { PasscodeHelp(gate: gate) }
            VStack(alignment: .leading) {
                // Held in memory only: what is written here is private.
                PostTextField(title: title, identifier: "evidence.reason",
                              text: Binding { model.reason } set: { model.edit($0) }, axis: .vertical)
                    .disabled(model.work == .sending || model.unanswered != nil)
                Text("evidence.reasonHelp").font(.footnote).foregroundStyle(.secondary)
                if !model.fits {
                    Text("verification.tooLong \(EvidenceCaseModel.reasonLimit)").font(.footnote).foregroundStyle(.red)
                }
            }
        }
    }
}

private struct Evidence: View {
    let model: EvidenceCaseModel
    let evidence: [ReviewEvidence]
    @Environment(\.locale) private var locale

    var body: some View {
        Section("evidence.heading") {
            if evidence.isEmpty { Text("evidence.none") }
            if model.work == .opening { ProgressView { Text("evidence.opening") } }
            if let notice = model.fileNotice {
                Text(FileCopy.notice(notice)).accessibilityIdentifier("evidence.fileNotice")
            }
        }
        .onChange(of: model.fileNotice) { if model.fileNotice != nil { announce("evidence.fileFailed", locale) } }
        ForEach(Array(evidence.enumerated()), id: \.element.id) { index, piece in
            Section {
                VStack(alignment: .leading, spacing: 8) {
                    Text(verbatim: piece.label).font(.headline)
                    Fact("evidence.kind", words: piece.kind.words)
                    if let issuer = piece.issuer { Fact("evidence.issuer", verbatim: issuer) }
                    if let issued = piece.issuedAt { Fact("evidence.issued", verbatim: issued) }
                    if let notes = piece.privateNotes { Fact("evidence.notes", verbatim: notes) }
                    if let file = piece.attachment {
                        Fact("evidence.file", words: file.status.words)
                    } else {
                        Text("evidence.noFile")
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("evidence.piece.\(index)")
                if let file = piece.attachment {
                    if file.status == .clean {
                        Button("attachments.open \(piece.label)") { Task { await model.open(piece) } }
                            .disabled(model.work != nil)
                            .accessibilityIdentifier("evidence.open.\(index)")
                    }
                    if !model.own {
                        ForEach(file.offered, id: \.self) { choice in
                            Button(LocalizedStringKey(choice.words)) {
                                closeKeyboard()
                                Task { await model.ask(choice, file: piece) }
                            }
                                .disabled(!model.canDecide)
                                .accessibilityIdentifier("evidence.file.\(index).\(choice.action)")
                        }
                    }
                }
            }
        }
    }
}

private struct Decide: View {
    let model: EvidenceCaseModel
    let item: EvidenceCase

    var body: some View {
        Section("moderation.actions") {
            if item.offered.isEmpty {
                Text("moderation.unknownState")
            }
            ForEach(item.offered, id: \.self) { choice in
                Button(LocalizedStringKey(choice.words)) {
                    closeKeyboard()
                    Task { await model.ask(choice) }
                }
                    .disabled(!model.canDecide)
                    .accessibilityIdentifier("evidence.choice.\(choice)")
            }
        }
    }
}

private struct Question: View {
    let model: EvidenceCaseModel
    let confirm: () -> Void

    var body: some View {
        if let asking = model.asking, let item = model.item {
            ReviewQuestion(title: "moderation.question", yes: LocalizedStringKey(asking.choice.words),
                           sending: model.work == .sending, waiting: model.work == .unlocking,
                           cancel: { model.cancel() }, confirm: confirm) {
                Section {
                    Fact("evidence.applicant", verbatim: item.applicant)
                    if let file = asking.file { Fact("evidence.file", verbatim: file.label) }
                    if case .address(_, let address) = item {
                        Fact("verification.street", verbatim: address.streetAddress)
                    }
                }
                Section {
                    Text(LocalizedStringKey(asking.choice.words)).font(.headline)
                    Text(LocalizedStringKey(item.effect(of: asking.choice)))
                        .accessibilityIdentifier("evidence.effect")
                }
                Section {
                    Fact("moderation.reasonGiven", verbatim: model.written)
                    Text("evidence.kept")
                }
            }
        }
    }
}
