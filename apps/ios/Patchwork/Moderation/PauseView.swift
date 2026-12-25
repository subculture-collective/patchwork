import SwiftUI

/// Pauses or resumes all of Patchwork, and shows where it stands now.
struct PauseView: View {
    @State private var model: PauseModel
    /// By this phone's clock. The server decides.
    @State private var oldSignIn = false
    private let gate: UnlockGate
    @Environment(NativeAuth.self) private var auth
    @Environment(ServiceMonitor.self) private var monitor
    @Environment(\.locale) private var locale

    init(queue: ModerationModel) {
        gate = queue.gate
        _model = State(initialValue: PauseModel(api: queue.api, gate: queue.gate) { [weak queue] in queue?.deny() })
    }

    var body: some View {
        let signInEnds = auth.state.identity?.signedInAt?.addingTimeInterval(PauseModel.signInWindow)
        ScrollViewReader { list in
            List {
                ServiceSection(model: model, read: read)
                if let service = model.service, !service.environmentOverride {
                    if model.notice != .noPasscode { PasscodeHelp(gate: gate) }
                    // Said before anything is typed, because signing in again clears it.
                    if oldSignIn, model.notice != .signInTooOld {
                        Section {
                            Text("moderation.pauseOldSignIn").accessibilityIdentifier("pause.oldSignIn")
                            SignInAgain()
                        }
                    }
                    if service.active {
                        Section {
                            Text("moderation.resumeHelp")
                            Button("moderation.resume") { model.ask(.resume) }
                                .disabled(model.working)
                                .accessibilityIdentifier("pause.resume")
                        }
                    } else {
                        PauseForm(model: model)
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("moderation.pauseTitle")
            .navigationBarTitleDisplayMode(.inline)
            .navigationBarBackButtonHidden(model.working)
            .coveredInAppSwitcher()
            .task { if model.service == nil { await read() } }
            .task(id: signInEnds) {
                oldSignIn = signInEnds.map { $0 <= .now } ?? false
                guard let signInEnds, !oldSignIn else { return }
                try? await Task.sleep(for: .seconds(signInEnds.timeIntervalSinceNow))
                if !Task.isCancelled { oldSignIn = true }
            }
            .onDisappear { model.cancel() }
            .sheet(isPresented: Binding { model.asking != nil } set: { if !$0 { model.cancel() } }) {
                PauseQuestion(model: model, confirm: confirm).environment(\.locale, locale)
            }
            .onChange(of: model.notice) { _, notice in
                guard let notice else { return }
                // The answer is at the top, and the button is far below it.
                list.showTop()
                announce(notice.words, locale)
            }
            .onChange(of: model.words) { _, words in if !model.loading { announce(words, locale) } }
        }
    }

    private func read() async {
        await model.read()
        await monitor.check()
    }

    private func confirm() {
        Task {
            await model.confirm(unlock: reviewWords("moderation.unlockReason", locale))
            // The notice above every screen should say the same as this one.
            await monitor.check()
        }
    }
}

private struct ServiceSection: View {
    let model: PauseModel
    let read: () async -> Void

    var body: some View {
        Section {
            Button("moderation.pauseRead") { Task { await read() } }
                .disabled(model.loading || model.working)
                .accessibilityIdentifier("pause.read")
                .id("top")
            if let notice = model.notice {
                Text(LocalizedStringKey(notice.words)).bold().accessibilityIdentifier("pause.notice")
                if notice == .signInTooOld { SignInAgain() }
            }
            if let refusal = model.refusal { Text(LocalizedStringKey(refusal.reviewWords)) }
            Text(LocalizedStringKey(model.words)).font(.headline).accessibilityIdentifier("pause.state")
            if let failure = model.failure { Text(LocalizedStringKey(failure.reviewWords)) }
            if let service = model.service, service.active {
                if !service.reasonCodes.isEmpty { ReasonsFact(reasons: service.reasonCodes) }
                Fact("moderation.pauseMessage", verbatim: service.publicMessage)
                TimeFact(name: "moderation.updated", time: service.updatedAt)
            }
            if model.service?.environmentOverride == true, model.notice != .override {
                Text("moderation.pauseOverride").accessibilityIdentifier("pause.override")
            }
        }
    }
}

private struct ReasonsFact: View {
    let reasons: [PauseReason]
    @Environment(\.locale) var locale

    var body: some View {
        Fact("moderation.reasons",
             verbatim: reasons.map { reviewWords($0.words, locale) }.formatted(.list(type: .and).locale(locale)))
    }
}

private struct SignInAgain: View {
    @Environment(NativeAuth.self) var auth

    var body: some View {
        Button("privacy.stepUpStart") { Task { await auth.signInAgain(notice: "SIGN_IN_AGAIN_SERVICE") } }
            .disabled(auth.busy)
            .accessibilityIdentifier("pause.signInAgain")
    }
}

private struct PauseEffects: View {
    var body: some View {
        Text("moderation.pauseStops").accessibilityIdentifier("pause.stops")
        Text("moderation.pauseKeeps")
    }
}

private struct PauseForm: View {
    let model: PauseModel
    @Environment(\.locale) var locale

    var body: some View {
        let standard = reviewWords("moderation.pauseMessageDefault", locale)
        let message = model.message ?? standard
        Group {
            Section { PauseEffects() }
            Section("moderation.pauseReasons") {
                ForEach(PauseReason.choices, id: \.self) { reason in
                    Toggle(LocalizedStringKey(reason.words),
                           isOn: Binding { model.reasons.contains(reason) } set: { model.choose(reason, $0) })
                        .accessibilityIdentifier("pause.reason.\(reason.rawValue)")
                }
            }
            Section {
                PostTextField(title: "moderation.pauseMessage", identifier: "pause.message",
                              text: Binding { model.message ?? standard } set: { model.edit($0) },
                              axis: .vertical)
            } footer: {
                Text("moderation.pauseMessageHelp \(PauseModel.written(message).utf16.count) \(ModerationAPI.messageLimit)")
            }
            Section {
                if model.reasons.isEmpty { Text("moderation.pauseChoose") }
                Button("moderation.pauseAsk") {
                    closeKeyboard()
                    model.ask(.pause, message: message)
                }
                .disabled(!model.canPause(message))
                .accessibilityIdentifier("pause.ask")
            }
        }
        .disabled(model.working)
    }
}

private struct PauseQuestion: View {
    let model: PauseModel
    let confirm: () -> Void

    var body: some View {
        switch model.asking {
        case .pause:
            ReviewQuestion(title: "moderation.pauseQuestion", yes: "moderation.pauseConfirm", sending: model.working,
                           cancel: { model.cancel() }, confirm: confirm) {
                Section { PauseEffects() }
                Section {
                    ReasonsFact(reasons: PauseReason.choices.filter(model.reasons.contains))
                    Fact("moderation.pauseMessage", verbatim: PauseModel.written(model.message ?? ""))
                }
            }
        case .resume:
            ReviewQuestion(title: "moderation.resumeQuestion", yes: "moderation.resume", sending: model.working,
                           cancel: { model.cancel() }, confirm: confirm) {
                Text("moderation.resumeHelp")
            }
        case nil: EmptyView()
        }
    }
}
