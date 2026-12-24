import SwiftUI
import UIKit

/// The signed-in person's data export, and deactivating or deleting their account.
struct AccountPrivacyView: View {
    @State private var model: AccountPrivacyModel
    @Environment(\.locale) private var locale

    init(member: Member, auth: NativeAuth) {
        _model = State(initialValue: AccountPrivacyModel(member: member, auth: auth, file: .onThisPhone))
    }

    var body: some View {
        List {
            export
            consequences
            if let choice = model.choice { form(choice) } else { choices }
        }
        .navigationTitle(Text("privacy.title"))
        .coveredInAppSwitcher()
        .onAppear { model.opened() }
        .onDisappear { model.closed() }
        .sheet(isPresented: Binding { model.sharing != nil } set: { if !$0 { model.endSharing() } }) {
            if let file = model.sharing {
                ShareSheet(file: file) { model.endSharing(failed: $0) }
                    .presentationDetents([.medium, .large])
            }
        }
        .onChange(of: model.exportMessage) { announce(model.exportMessage, locale) }
        .onChange(of: model.step) { announce(stepMessage, locale) }
    }

    private var export: some View {
        Section {
            Text("privacy.exportHelp")
            Text("privacy.exportFile")
            Button(model.work == .exporting ? "privacy.exportBusy" : "privacy.exportStart") {
                Task { await model.export() }
            }
            .disabled(model.work != nil)
            .accessibilityIdentifier("privacy.export")
            if let message = model.exportMessage {
                Text(LocalizedStringKey(message)).accessibilityIdentifier("privacy.exportMessage")
            }
        } header: {
            Text("privacy.export")
        }
    }

    /// The same for both choices, because the server does the same for both.
    @ViewBuilder private var consequences: some View {
        Section("privacy.close") {
            Text("privacy.closeSame")
            Text("privacy.removed")
            Text("privacy.owned")
            Text("privacy.gifts")
        }
        Section("privacy.kept") {
            Text("privacy.keptSafety")
            Text("privacy.keptCases")
            Text("privacy.keptAudit")
            Text("privacy.keptReceipt")
            Text("privacy.keptMarker")
            Text("privacy.keptPayments")
            Text("privacy.keptFiles")
        }
        Section("privacy.provider") {
            Text("privacy.providerHelp").accessibilityIdentifier("privacy.provider")
        }
    }

    private var choices: some View {
        Section {
            Button("privacy.deactivate") { model.choose(.deactivate) }
                .accessibilityIdentifier("privacy.deactivate")
            Button("privacy.delete", role: .destructive) { model.choose(.delete) }
                .accessibilityIdentifier("privacy.delete")
        }
        .disabled(model.work != nil)
    }

    private func form(_ choice: CloseAccount) -> some View {
        let deleting = choice == .delete
        return Section {
            Text(deleting ? "privacy.deleteConfirm" : "privacy.deactivateConfirm")
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("privacy.question")
            Text("privacy.account \(model.did)")
            Text(deleting ? "privacy.deleteHelp" : "privacy.deactivateHelp")
            if deleting {
                Toggle("privacy.deleteUnderstood", isOn: $model.understood)
                    .accessibilityIdentifier("privacy.understood")
            }
            outcome
            Button(confirmTitle(deleting), role: .destructive) { Task { await model.confirm() } }
                .disabled(deleting && !model.understood)
                .accessibilityIdentifier("privacy.confirm")
            // "Keep my account" would promise something that is not known without an answer.
            if model.step != .unknown {
                Button("privacy.keep") { model.choose(nil) }.accessibilityIdentifier("privacy.keep")
            }
        }
        .disabled(model.work != nil)
    }

    @ViewBuilder private var outcome: some View {
        if let message = stepMessage {
            Text(LocalizedStringKey(message)).accessibilityIdentifier("privacy.outcome")
        }
        if let reason = model.refusalMessage {
            Text(LocalizedStringKey(reason)).accessibilityIdentifier("privacy.reason")
        }
        if model.step == .unknown {
            Button(model.work == .checking ? "privacy.checking" : "privacy.check") { Task { await model.check() } }
                .accessibilityIdentifier("privacy.check")
        }
        if model.step == .refused(AccountPrivacyModel.stepUp) {
            Button("privacy.stepUpStart") { Task { await model.signInAgain() } }
                .accessibilityIdentifier("privacy.stepUpStart")
        }
    }

    private var stepMessage: String? {
        switch model.step {
        case .asking: nil
        case .refused(AccountPrivacyModel.stepUp): "privacy.stepUp"
        case .refused: "privacy.refused"
        case .unknown: "privacy.noAnswer"
        case .stillOpen: "privacy.stillOpen"
        }
    }

    private func confirmTitle(_ deleting: Bool) -> LocalizedStringKey {
        if model.work == .closing { return deleting ? "privacy.deleting" : "privacy.deactivating" }
        if model.step == .unknown { return "privacy.sendAgain" }
        return deleting ? "privacy.deleteSubmit" : "privacy.deactivateSubmit"
    }
}

/// The system's share sheet for one file. `ended` is told whether sharing failed.
private struct ShareSheet: UIViewControllerRepresentable {
    let file: URL
    let ended: (Bool) -> Void

    func makeUIViewController(context: Context) -> UIActivityViewController {
        let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
        // Every app, and with Handoff other devices, could read it from the clipboard.
        sheet.excludedActivityTypes = [.copyToPasteboard]
        sheet.completionWithItemsHandler = { _, _, _, error in ended(error != nil) }
        return sheet
    }

    func updateUIViewController(_ sheet: UIActivityViewController, context: Context) {}
}
