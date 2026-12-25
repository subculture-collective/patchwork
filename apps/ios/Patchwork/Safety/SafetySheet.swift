import SwiftUI

extension View {
    /// Shows the questions asked inside this screen. It is outside the member's screens, so that a question
    /// stays while the screen that asked it is cleared.
    func safetyQuestions(_ host: SafetyHost) -> some View { modifier(SafetyQuestions(host: host)) }
}

private struct SafetyQuestions: ViewModifier {
    let host: SafetyHost
    // Not private: that would make the memberwise initializer private too.
    @Environment(NativeAuth.self) var auth
    @Environment(\.locale) var locale

    func body(content: Content) -> some View {
        content
            .environment(\.safetyHost, host)
            .sheet(isPresented: Binding { auth.safety?.host == host } set: { if !$0 { auth.safety?.close() } }) {
                if let safety = auth.safety { SafetySheet(model: safety).environment(\.locale, locale) }
            }
    }
}

/// One question, its answer and what became of it.
private struct SafetySheet: View {
    let model: SafetyModel
    @Environment(\.locale) var locale

    var body: some View {
        let title: LocalizedStringKey = model.report == nil ? "safety.blockQuestion" : "safety.reportTitle"
        let progress = model.progress
        let close: LocalizedStringKey = progress.done || progress.unconfirmed ? "posting.sheetClose" : "groups.cancel"
        NavigationStack {
            List {
                if let report = model.report {
                    ReportForm(model: model, report: report)
                } else if let block = model.block {
                    BlockQuestion(model: model, block: block)
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle(Text(title))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(close) { model.close() }
                        .disabled(progress.busy)
                        .accessibilityIdentifier("safety.close")
                }
            }
        }
        .interactiveDismissDisabled(progress.busy)
        .coveredInAppSwitcher()
        .onChange(of: progress) { _, now in
            guard let message = now.messages.first else { return }
            let words = LocalizedStringResource(String.LocalizationValue(message), locale: locale)
            AccessibilityNotification.Announcement(String(localized: words)).post()
        }
    }
}

private struct ReportForm: View {
    let model: SafetyModel
    let report: SafetyReport

    var body: some View {
        let progress = report.progress
        if !progress.done {
            Section {
                Text("safety.reportExplained").accessibilityIdentifier("safety.reportExplained")
                Text("outcomes.notEmergency").accessibilityIdentifier("safety.emergency")
            }
            Group {
                Section {
                    Picker("safety.reason", selection: Binding { report.reason } set: {
                        model.edit(reason: $0, details: report.details)
                    }) {
                        ForEach(ReportReason.allCases, id: \.self) { reason in
                            Text(label(reason)).tag(Optional(reason))
                                .accessibilityIdentifier("safety.reason.\(reason.rawValue)")
                        }
                    }
                    .pickerStyle(.inline)
                }
                Section {
                    // Held in memory only: what is written here is private.
                    PostTextField(title: "safety.details", identifier: "safety.details",
                                  text: Binding { (model.report ?? report).details } set: {
                        model.edit(reason: (model.report ?? report).reason, details: $0)
                    }, axis: .vertical)
                } footer: {
                    VStack(alignment: .leading) {
                        Text("safety.detailsHelp \(report.text.utf16.count) \(SafetyAPI.detailsLimit)")
                        if report.tooLong {
                            Text("safety.shorten").foregroundStyle(.red).accessibilityIdentifier("safety.shorten")
                        }
                    }
                }
            }
            .disabled(progress.busy || progress.unconfirmed)
        }
        AnswerRows(progress: progress, send: "safety.reportSend", sending: "safety.reportSending",
                   ready: report.reason != nil && !report.tooLong, identifier: "safety.report") {
            Task { await model.sendReport() }
        }
    }

    private func label(_ reason: ReportReason) -> LocalizedStringKey {
        switch reason {
        case .spam: "safety.reasonSpam"
        case .abuse: "safety.reasonAbuse"
        case .fraud: "safety.reasonFraud"
        case .other: "safety.reasonOther"
        }
    }
}

private struct BlockQuestion: View {
    let model: SafetyModel
    let block: SafetyBlock

    var body: some View {
        Section {
            Group {
                if let name = block.name { Text(verbatim: name) } else { Text("safety.thisPerson") }
            }
            .font(.headline).accessibilityIdentifier("safety.block.name")
            if !block.progress.done {
                Text("safety.blockHides")
                Text("safety.blockArrangements")
                Text("safety.blockContact")
                Text("safety.blockGroups")
                Text("safety.blockPrivate")
                Text("safety.blockLasting").accessibilityIdentifier("safety.block.lasting")
                Text("safety.blockClears")
            }
        }
        AnswerRows(progress: block.progress, send: "safety.blockConfirm", sending: "safety.blocking",
                   destructive: true, identifier: "safety.block") {
            Task { await model.confirmBlock() }
        }
    }
}

/// What the server said, beside the button that asks it.
private struct AnswerRows: View {
    let progress: SafetyProgress
    let send, sending: LocalizedStringKey
    var ready = true
    var destructive = false
    let identifier: String
    let act: () -> Void

    var body: some View {
        Section {
            ForEach(progress.messages, id: \.self) {
                Text(LocalizedStringKey($0)).accessibilityIdentifier("\(identifier).message")
            }
            if progress.busy { ProgressView { Text(sending) } }
            if !progress.done {
                Button(progress.unconfirmed ? "outcomes.retry" : send, role: destructive ? .destructive : nil, action: act)
                    .disabled(!ready || progress.busy)
                    .accessibilityIdentifier("\(identifier).confirm")
            }
        }
    }
}
