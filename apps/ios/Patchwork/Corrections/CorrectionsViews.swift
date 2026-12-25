import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// The report about one listing: the form, its receipt, and the check of a receipt.
struct ListingReport: View {
    let uri: String
    /// The listing covers itself in the app switcher while this is open.
    @Binding var open: Bool
    @Environment(NativeAuth.self) private var auth
    @Environment(CorrectionsKeeper.self) private var keeper
    @Environment(\.locale) private var locale

    var body: some View {
        let model = keeper.model(for: auth)
        Section {
            Button("corrections.report") { open.toggle() }
                .accessibilityValue(Text(open ? LocalizedStringKey("corrections.shown") : "corrections.hidden"))
                .accessibilityIdentifier("corrections.report.open")
        }
        if open {
            form(model)
            Section("corrections.checkTitle") { ReceiptCheck(place: uri, model: model) }
        }
    }

    private func form(_ model: CorrectionsModel) -> some View {
        let report = model.report(uri)
        // Until the saved session has been checked, nobody can say whether this report is a member's.
        let ready = auth.state.phase == .ready || (!auth.busy && auth.state.phase != .checking)
        return Section {
            Text("corrections.privacy")
            if report.sent {
                Text(LocalizedStringKey(report.message ?? "corrections.submitted"))
                    .accessibilityIdentifier("corrections.sent")
            } else {
                Picker("corrections.category", selection: Binding { report.category } set: {
                    model.edit(uri, category: $0, text: report.text)
                }) {
                    ForEach(CorrectionsModel.categories, id: \.self) { Text(CorrectionsCopy.category($0)).tag($0) }
                }
                .disabled(report.busy)
                .accessibilityIdentifier("corrections.category")
                CorrectionFields(text: Binding { model.report(uri).text } set: {
                    model.edit(uri, category: model.report(uri).category, text: $0)
                }, label: "corrections.explanation", identifier: "corrections", disabled: report.busy)
                if let message = report.message {
                    Text(LocalizedStringKey(message)).accessibilityIdentifier("corrections.message")
                }
                if report.unanswered {
                    Text("corrections.unanswered").accessibilityIdentifier("corrections.unanswered")
                }
                Button(report.busy ? LocalizedStringKey("corrections.sending") : "corrections.submit") {
                    Task {
                        await model.submit(uri)
                        let after = model.report(uri)
                        announce(after.message ?? (after.sent ? "corrections.submitted" : nil), locale)
                    }
                }
                .disabled(!ready || report.busy || !report.text.complete)
                .accessibilityIdentifier("corrections.submit")
            }
            if let receipt = report.receipt, !report.busy {
                ReceiptRows(receipt: receipt).id(receipt)
                if report.sent {
                    Button("corrections.forget") { model.forget(uri) }.accessibilityIdentifier("corrections.forget")
                }
            }
        }
    }
}

/// Where someone who is not signed in checks a report.
struct ReceiptCheckView: View {
    @Environment(NativeAuth.self) private var auth
    @Environment(CorrectionsKeeper.self) private var keeper

    var body: some View {
        List {
            Section { ReceiptCheck(place: "", model: keeper.model(for: auth)) }
        }
        .scrollDismissesKeyboard(.interactively)
        .screenTitle("corrections.checkTitle")
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
    }
}

/// A member's own reports. No receipt is needed.
struct MyCorrectionsView: View {
    @Environment(NativeAuth.self) private var auth
    @Environment(CorrectionsKeeper.self) private var keeper
    @Environment(\.locale) private var locale

    var body: some View {
        let model = keeper.model(for: auth)
        let mine = model.mine
        List {
            Section {
                Button("corrections.refresh") { load(model, mine.page) }
                    .disabled(mine.busy)
                    .accessibilityIdentifier("corrections.mine.refresh")
                if mine.busy { ProgressView { Text("corrections.loading") } }
                if let failure = mine.failure {
                    Text(LocalizedStringKey(failure)).accessibilityIdentifier("corrections.mine.error")
                }
                if !mine.busy && mine.items?.isEmpty == true {
                    Text("corrections.empty").accessibilityIdentifier("corrections.mine.empty")
                }
            }
            ForEach(mine.items ?? []) { correction in
                Section { CorrectionRows(correction: correction, place: nil, model: model) }
            }
            if mine.page > 1 || mine.hasNext {
                Section {
                    if mine.page > 1 {
                        Button("corrections.previous") { load(model, mine.page - 1) }.disabled(mine.busy)
                    }
                    if mine.hasNext {
                        Button("corrections.next") { load(model, mine.page + 1) }
                            .disabled(mine.busy)
                            .accessibilityIdentifier("corrections.mine.next")
                    }
                }
            }
            Section("corrections.checkTitle") { ReceiptCheck(place: "", model: model) }
        }
        .scrollDismissesKeyboard(.interactively)
        .screenTitle("corrections.mine")
        .coveredInAppSwitcher()
        // A reviewer may have decided something since the screen was last open.
        .task { await model.load(model.mine.page) }
    }

    private func load(_ model: CorrectionsModel, _ page: Int) {
        Task {
            await model.load(page)
            announce(model.mine.failure, locale)
        }
    }
}

/// `place` is the listing this is shown on, or "" away from one.
private struct ReceiptCheck: View {
    let place: String
    let model: CorrectionsModel
    @Environment(\.locale) private var locale

    var body: some View {
        let lookup = model.lookup(place)
        let valid = Receipt.isValid(lookup.receipt)
        // A secure field: the keyboard does not learn or suggest the receipt, which works like a password.
        SecureField("corrections.receipt",
                    text: Binding { model.lookup(place).receipt } set: { model.edit(receipt: $0, at: place) })
            .textContentType(.oneTimeCode)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .disabled(lookup.busy)
            .accessibilityIdentifier("corrections.receipt")
        if !lookup.receipt.isEmpty && !valid {
            Text("corrections.receiptInvalid").font(.footnote).foregroundStyle(.red)
        }
        Button(lookup.busy ? LocalizedStringKey("corrections.checking") : "corrections.check") {
            Task {
                await model.check(place)
                let after = model.lookup(place)
                announce(after.message ?? after.correction.map { CorrectionsCopy.status($0.status) }, locale)
            }
        }
        .disabled(lookup.busy || !valid)
        .accessibilityIdentifier("corrections.check")
        if !lookup.receipt.isEmpty {
            Button("corrections.clear") { model.edit(receipt: "", at: place) }
                .disabled(lookup.busy)
                .accessibilityIdentifier("corrections.clear")
        }
        if let message = lookup.message {
            Text(LocalizedStringKey(message)).accessibilityIdentifier("corrections.lookup.message")
        }
        if let correction = lookup.correction {
            CorrectionRows(correction: correction, place: place, model: model)
        }
    }
}

/// One report as the web shows it, with the answer form while the reviewer is waiting.
private struct CorrectionRows: View {
    let correction: Correction
    let place: String?
    let model: CorrectionsModel
    @Environment(\.locale) private var locale

    var body: some View {
        let followUp = model.followUp(correction.id)
        Text(LocalizedStringKey(CorrectionsCopy.status(correction.status))).font(.headline)
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("corrections.status.\(correction.id)")
        ForEach(correction.changes, id: \.field) { change in
            let value = change.value.isEmpty ? line("corrections.removed") : change.value
            Text(verbatim: line("corrections.fieldLine \(line(CorrectionsCopy.field(change.field))) \(value)"))
        }
        if !correction.explanation.isEmpty { Text(verbatim: correction.explanation) }
        if !correction.response.isEmpty { Text(verbatim: correction.response) }
        Link("corrections.viewListing", destination: ResourceListing.shareURL(
            web: AppConfiguration.current.webOrigin, uri: correction.resourceURI))
        if correction.status == "needs-information" {
            CorrectionFields(text: Binding { model.followUp(correction.id).text }
                                set: { model.edit(followUp: correction.id, text: $0) },
                             label: "corrections.followup", identifier: "corrections.followup", disabled: followUp.busy)
            Button(followUp.busy ? LocalizedStringKey("corrections.sending") : "corrections.followupSend") {
                Task {
                    await model.respond(to: correction, at: place)
                    announce(model.followUp(correction.id).message, locale)
                }
            }
            .disabled(followUp.busy || !followUp.text.complete)
            .accessibilityIdentifier("corrections.followup.send")
        }
        if let message = followUp.message {
            Text(LocalizedStringKey(message)).accessibilityIdentifier("corrections.followup.message")
        }
    }

    private func line(_ copy: String.LocalizationValue) -> String {
        String(localized: LocalizedStringResource(copy, locale: locale))
    }

    private func line(_ key: String) -> String { line(String.LocalizationValue(key)) }
}

/// Shown as text that cannot be selected, so the only way to copy it keeps it on this phone.
private struct ReceiptRows: View {
    let receipt: String
    @State private var copied = false

    var body: some View {
        Text("corrections.receiptHelp")
        Text(verbatim: receipt).font(.body.monospaced()).accessibilityIdentifier("corrections.code")
        Button {
            UIPasteboard.general.setItems([[UTType.plainText.identifier: receipt]], options: [.localOnly: true])
            copied = true
        } label: {
            Text(copied ? LocalizedStringKey("corrections.copied") : "corrections.copy")
        }
        .accessibilityIdentifier("corrections.copy")
        Text("corrections.receiptNotSaved").font(.footnote)
    }
}

private struct CorrectionFields: View {
    @Binding var text: CorrectionText
    let label: LocalizedStringKey
    let identifier: String
    let disabled: Bool

    var body: some View {
        PostTextField(title: label, identifier: identifier + ".explanation", text: $text.explanation, axis: .vertical)
            .disabled(disabled)
        Text("corrections.explanationLimit \(CorrectionText.shortest) \(CorrectionText.longest)").font(.footnote)
            .foregroundStyle(text.explanation.isEmpty || text.explanationValid ? Color.secondary : .red)
        PostTextField(title: "corrections.source", identifier: identifier + ".source", text: $text.source)
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .disabled(disabled)
        if !text.sourceValid {
            Text("corrections.sourceInvalid").font(.footnote).foregroundStyle(.red)
        }
    }
}

/// The catalog key for each value the server sends.
enum CorrectionsCopy {
    static func category(_ category: String) -> LocalizedStringKey {
        switch category {
        case "contact": "corrections.categoryContact"
        case "hours": "corrections.categoryHours"
        case "access": "corrections.categoryAccess"
        case "closure": "corrections.categoryClosure"
        default: "corrections.categoryOther"
        }
    }

    static func status(_ status: String) -> String {
        switch status {
        case "pending": "corrections.statusPending"
        case "needs-information": "corrections.statusNeedsInformation"
        case "applied": "corrections.statusApplied"
        case "denied": "corrections.statusDenied"
        case "duplicate": "corrections.statusDuplicate"
        default: "corrections.statusUnknown"
        }
    }

    static func field(_ field: String) -> String {
        switch field {
        case "name": "corrections.fieldName"
        case "openHours": "corrections.fieldHours"
        case "eligibilityNotes": "corrections.fieldAccess"
        case "url": "corrections.fieldUrl"
        default: "corrections.fieldPhone"
        }
    }
}

/// VoiceOver would not otherwise notice what a request said further down the list.
@MainActor func announce(_ key: String?, _ locale: Locale) {
    guard let key else { return }
    let words = String(localized: LocalizedStringResource(String.LocalizationValue(key), locale: locale))
    AccessibilityNotification.Announcement(words).post()
}
