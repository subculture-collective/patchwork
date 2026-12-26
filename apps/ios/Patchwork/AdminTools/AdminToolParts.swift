import SwiftUI
import UniformTypeIdentifiers

extension AdminToolModel {
    /// What became of the last request, in the app's language. A new address says so itself.
    func words(_ locale: Locale) -> String? {
        guard let notice else { return nil }
        func text(_ words: String.LocalizationValue) -> String {
            String(localized: LocalizedStringResource(words, locale: locale))
        }
        switch notice {
        case .done:
            switch act {
            case .revokeInvitation: return text("invites.revokeDone")
            case .revokeLink: return text("provider.revokeDone")
            case .suspend(let recipient, _): return text("donations.suspendDone \(recipient.name)")
            case .restore(let recipient, _): return text("donations.restoreDone \(recipient.name)")
            case .createInvitation, .createLink, nil: return nil
            }
        case .alreadySuspended:
            guard case .suspend(let recipient, _) = act else { return nil }
            return text("donations.already \(recipient.name)")
        case .changed: return text("donations.changed")
        case .unanswered: return text("admin.unanswered")
        case .maybeMade: return text("admin.maybeMade")
        case .notYet: return text("admin.notYet")
        case .unsure: return text("admin.unsure")
        case .noPasscode: return text("moderation.noPasscode")
        case .notUnlocked: return text("moderation.notUnlocked")
        case .refused: return reviewWords(refusal?.refusalWords ?? "moderation.refused", locale)
        }
    }

    /// The server runs without this service, so there is nothing to list or to change.
    var off: Bool { failure.map { AdminToolsAPI.off.contains($0.code) } ?? false }
}

private extension RequestFailure {
    /// Why the server refused an administrator's request.
    var refusalWords: String {
        switch code {
        case _ where AdminToolsAPI.off.contains(code): listWords
        case "SIGNUP_INVITATION_NOT_FOUND": "invites.missing"
        case "RESOURCE_ALREADY_CLAIMED": "provider.claimed"
        case "RESOURCE_NOT_FOUND": "provider.unlisted"
        case "INVALID_LISTING_DETAILS": "provider.invalid"
        case "PAYMENT_RECIPIENT_NOT_SUSPENDED": "donations.notSuspended"
        case "PAYMENT_RECIPIENT_NOT_FOUND", "PAYMENT_RECIPIENT_CLOSED": "donations.missing"
        default: "moderation.refused"
        }
    }

    /// Why a list could not be read.
    var listWords: String {
        switch code {
        case "SIGNUP_INVITATIONS_UNAVAILABLE": "invites.off"
        case "PAYMENTS_UNAVAILABLE": "donations.off"
        default: reviewWords
        }
    }

    /// What the person can do about a refusal that has no words of its own, for example wait.
    var refusalHint: String? {
        refusalWords == "moderation.refused" && reviewWords != "member.failed" ? reviewWords : nil
    }
}

/// What became of the last request, and reading the list again.
struct AdminStatus<Item: AdminItem>: View {
    let model: AdminToolModel<Item>
    let tag: String
    @Environment(\.locale) var locale

    var body: some View {
        Section {
            Button("listingReview.refresh") { Task { await model.refresh() } }
                .disabled(model.loading || model.sending)
                .accessibilityIdentifier("\(tag).refresh")
                .id("top")
            if model.loading { ProgressView { Text("moderation.loading") } }
            if let words = model.words(locale) {
                Text(verbatim: words).bold().accessibilityIdentifier("\(tag).notice")
            }
            if let hint = model.refusal?.refusalHint { Text(LocalizedStringKey(hint)) }
            if let failure = model.failure {
                Text(LocalizedStringKey(failure.listWords)).accessibilityIdentifier("\(tag).failure")
                if model.items != nil { Text("moderation.queueOld") }
            }
        }
        if model.notice != .noPasscode { PasscodeHelp(gate: model.gate) }
    }
}

/// The new address. Its text cannot be selected, so it leaves the app only through these two buttons.
struct NewAddress: View {
    let address: OneTimeAddress
    let title: LocalizedStringKey
    let tag: String
    // Not private: that would make the memberwise initializer private too.
    @State var copied = false

    var body: some View {
        Section {
            Text(title).bold().accessibilityIdentifier("\(tag).created")
            Text(verbatim: address.url).font(.body.monospaced()).accessibilityIdentifier("\(tag).secret")
            Button {
                UIPasteboard.general.setItems([[UTType.plainText.identifier: address.url]],
                                              options: [.localOnly: true, .expirationDate: Date.now + 600])
                copied = true
            } label: {
                Text(copied ? LocalizedStringKey("corrections.copied") : "admin.copy")
            }
            .accessibilityIdentifier("\(tag).copy")
            // Shared as text: for a URL, iOS would open the page to show a preview of it.
            ShareLink(item: address.url) { Text("admin.share") }.accessibilityIdentifier("\(tag).share")
        } footer: {
            Text("admin.copyLimits")
        }
        .onChange(of: address) { copied = false }
    }
}

/// The list, one section for each entry. `entry` shows the entry at a position.
struct AdminEntries<Item: AdminItem, Entry: View>: View {
    let model: AdminToolModel<Item>
    var title: LocalizedStringKey?
    let none: LocalizedStringKey
    let tag: String
    @ViewBuilder let entry: (Int, Item) -> Entry

    var body: some View {
        if let items = model.items {
            if items.isEmpty {
                Section { Text(none).accessibilityIdentifier("\(tag).empty") } header: { heading(0) }
            }
            ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                Section {
                    if model.fresh.contains(item.id) {
                        Text("admin.new").bold().accessibilityIdentifier("\(tag).new.\(index)")
                    }
                    entry(index, item)
                } header: { heading(index) }
            }
        }
    }

    @ViewBuilder private func heading(_ index: Int) -> some View {
        if index == 0, let title { Text(title) }
    }
}

/// What the administrator's screens have in common. Without a model it does nothing.
struct AdminTool<Item: AdminItem>: ViewModifier {
    let model: AdminToolModel<Item>?
    /// Whether this person's role allows the screen. The server checks every request.
    let allowed: Bool
    let tag: String
    /// What a new address says about itself.
    var created: String?
    let list: ScrollViewProxy
    @Environment(NativeAuth.self) var auth
    @Environment(\.locale) var locale

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: Binding { model?.asking != nil } set: { if !$0 { model?.cancel() } }) {
                if let model { AdminQuestion(model: model, tag: tag).environment(\.locale, locale) }
            }
            .onChange(of: model?.notice) { _, notice in
                guard notice != nil else { return }
                // The answer is at the top, and the button is far below it.
                list.showTop()
                say(model?.words(locale) ?? created.map { reviewWords($0, locale) })
            }
            .onChange(of: model?.failure?.code) { say(model?.failure.map { reviewWords($0.listWords, locale) }) }
            .onChange(of: allowed) { if !allowed { model?.deny() } }
            .onChange(of: model?.denied) { _, denied in
                // The server took the role away, so the app should not offer this any more.
                if denied == true { Task { await auth.recheck() } }
            }
    }

    private func say(_ words: String?) {
        if let words { AccessibilityNotification.Announcement(words).post() }
    }
}

/// Asks before anything is sent, with what will be sent and what it does.
private struct AdminQuestion<Item: AdminItem>: View {
    let model: AdminToolModel<Item>
    let tag: String
    @Environment(\.locale) var locale

    var body: some View {
        switch model.asking {
        case .createInvitation(let hours):
            question("invites.createQuestion", yes: "invites.create", effect: "invites.createEffect") {
                Fact("invites.validFor", words: invitationHours(hours))
            }
        case .createLink(_, let recipient, let page):
            question("provider.createQuestion", yes: "provider.create", effect: "provider.createEffect") {
                Fact("provider.recipient", verbatim: recipient)
                Fact("provider.page", verbatim: page)
            }
        case .revokeInvitation(let invitation):
            question("invites.revokeQuestion", yes: "invites.revoke", effect: "invites.revokeEffect") {
                Text("invites.expires \(adminTime(invitation.expiresAt, locale))")
            }
        case .revokeLink(let link):
            question("provider.revokeQuestion", yes: "provider.revoke", effect: "provider.revokeEffect") {
                Text(verbatim: link.recipient)
            }
        case .suspend(let recipient, let reason):
            question("donations.suspendQuestion", yes: "donations.suspendYes", effect: "donations.suspendEffect") {
                decided(recipient, reason)
            }
        case .restore(let recipient, let reason):
            question("donations.restoreQuestion", yes: "donations.restoreYes", effect: "donations.restoreEffect") {
                decided(recipient, reason)
            }
        case nil: EmptyView()
        }
    }

    private func question(_ title: LocalizedStringKey, yes: LocalizedStringKey, effect: LocalizedStringKey,
                          @ViewBuilder facts: () -> some View) -> some View {
        ReviewQuestion(title: title, yes: yes, sending: model.sending, cancel: { model.cancel() }, confirm: confirm) {
            Section { facts() }
            Section { Text(effect).accessibilityIdentifier("\(tag).question.effect") }
        }
    }

    @ViewBuilder private func decided(_ recipient: DonationRecipient, _ reason: String) -> some View {
        Text(verbatim: recipient.name).font(.headline)
        Fact("donations.gifts", verbatim: recipient.monthlyGifts.formatted(.number.locale(locale)))
            .accessibilityIdentifier("\(tag).question.gifts")
        Fact("donations.reason", verbatim: reason)
    }

    private func confirm() {
        Task { await model.confirm(unlock: reviewWords("moderation.unlockReason", locale)) }
    }
}

/// The catalog key for how long an invitation works.
func invitationHours(_ hours: Int) -> String {
    switch hours {
    case 1: "invites.hour"
    case 24: "invites.day"
    case 168: "invites.week"
    default: "invites.month"
    }
}

/// A time as the server wrote it, inside a sentence in the app's language.
func adminTime(_ time: String, _ locale: Locale, clock: Date.FormatStyle.TimeStyle = .shortened) -> String {
    Date(server: time)?.formatted(Date.FormatStyle(date: .abbreviated, time: clock).locale(locale)) ?? time
}
