import SwiftUI

/// Links that let people sign up while registration needs an invitation. Administrators only.
struct InvitationsView: View {
    @State private var model: AdminToolModel<InvitationLink>
    @Environment(NativeAuth.self) private var auth
    @Environment(\.locale) private var locale

    init(member: Member) {
        _model = State(initialValue: AdminToolModel(
            member: member, web: AppConfiguration.current.webOrigin,
            gate: UnlockGate(lock: PhoneLock.standard())) { try await $0.invitations() })
    }

    var body: some View {
        let allowed = auth.state.identity?.administers == true
        ScrollViewReader { list in
            List {
                if model.denied || !allowed {
                    Text("invites.denied").accessibilityIdentifier("invitations.denied")
                } else {
                    Section { Text("invites.help") }
                    AdminStatus(model: model, tag: "invitations")
                    if let address = model.secret {
                        NewAddress(address: address, title: "invites.created", tag: "invitations")
                    }
                    if !model.off {
                        form
                        AdminEntries(model: model, title: "invites.recent", none: "invites.none", tag: "invitations",
                                     entry: row)
                    }
                }
            }
            .screenTitle("invites.title")
            .navigationBarTitleDisplayMode(.inline)
            .coveredInAppSwitcher()
            .modifier(AdminTool(model: model, allowed: allowed, tag: "invitations", created: "invites.created",
                                list: list))
            .task { if allowed { await model.start() } }
            .onDisappear { model.leave() }
        }
    }

    private var form: some View {
        Section("invites.createHeading") {
            Picker("invites.validFor", selection: Binding { model.form.hours } set: { hours in
                model.edit { $0.hours = hours }
            }) {
                ForEach(AdminForm.hours, id: \.self) { Text(LocalizedStringKey(invitationHours($0))).tag($0) }
            }
            .disabled(!model.writable)
            .accessibilityIdentifier("invitations.hours")
            Button("invites.create") { model.ask(.createInvitation(hours: model.form.hours)) }
                .disabled(!model.ready)
                .accessibilityIdentifier("invitations.create")
        }
    }

    @ViewBuilder private func row(_ index: Int, _ invitation: InvitationLink) -> some View {
        let expires = adminTime(invitation.expiresAt, locale)
        VStack(alignment: .leading) {
            Text(LocalizedStringKey(invitation.status.words)).font(.headline)
            Text("invites.expires \(expires)")
            Text("invites.signups \(invitation.signups)")
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("invitations.item.\(index)")
        if invitation.open {
            Button("invites.revoke", role: .destructive) { model.ask(.revokeInvitation(invitation)) }
                .disabled(!model.ready)
                .accessibilityLabel(Text("invites.revokeNamed \(expires)"))
                .accessibilityIdentifier("invitations.revoke.\(index)")
        }
    }
}

/// The organizations that receive donations, and the decision to stop or allow them.
struct DonationsView: View {
    @State private var model: AdminToolModel<DonationRecipient>
    @Environment(NativeAuth.self) private var auth
    @Environment(\.locale) private var locale

    init(member: Member) {
        _model = State(initialValue: AdminToolModel(
            member: member, web: AppConfiguration.current.webOrigin,
            gate: UnlockGate(lock: PhoneLock.standard())) { try await $0.recipients() })
    }

    var body: some View {
        let allowed = auth.state.identity?.moderates == true
        ScrollViewReader { list in
            List {
                if model.denied || !allowed {
                    Text("moderation.denied").accessibilityIdentifier("donations.denied")
                } else {
                    Section { Text("donations.help").accessibilityIdentifier("donations.help") }
                    AdminStatus(model: model, tag: "donations")
                    if let target = model.form.target {
                        DonationDecision(model: model, target: target)
                    } else {
                        AdminEntries(model: model, none: "donations.none", tag: "donations", entry: row)
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("donations.title")
            .navigationBarTitleDisplayMode(.inline)
            // While a reason can be written, only the button above it goes back, and it goes back to the list.
            .navigationBarBackButtonHidden(model.form.target != nil && model.lost == nil)
            .coveredInAppSwitcher()
            .modifier(AdminTool(model: model, allowed: allowed, tag: "donations", list: list))
            .onChange(of: model.form.target?.id) { _, target in if target != nil { list.showTop() } }
            .task { if allowed { await model.start() } }
            .onDisappear { model.leave() }
        }
    }

    @ViewBuilder private func row(_ index: Int, _ recipient: DonationRecipient) -> some View {
        DonationFacts(recipient: recipient).accessibilityIdentifier("donations.item.\(index)")
        // Nothing can be decided about a state from a newer server.
        if recipient.decision("") != nil {
            Button(recipient.status == .suspended ? "donations.restore \(recipient.name)"
                   : "donations.suspend \(recipient.name)") {
                Task { await model.choose(recipient) }
            }
            .disabled(!model.ready)
            .accessibilityIdentifier("donations.choose.\(index)")
        }
    }
}

private struct DonationFacts: View {
    let recipient: DonationRecipient
    @Environment(\.locale) var locale

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: recipient.name).font(.headline)
            Text(LocalizedStringKey(recipient.status.words))
            Fact("donations.gifts", verbatim: recipient.monthlyGifts.formatted(.number.locale(locale)))
            if let reason = recipient.reason { Fact("donations.reasonNow", verbatim: reason) }
            TimeFact(name: "donations.updated", time: recipient.updatedAt)
        }
        .accessibilityElement(children: .combine)
    }
}

/// The reason for one decision, with the organization as it was read when this opened.
private struct DonationDecision: View {
    let model: AdminToolModel<DonationRecipient>
    let target: DonationRecipient

    var body: some View {
        Section {
            Button("donations.back") { model.putBack() }
                .disabled(!model.writable)
                .accessibilityIdentifier("donations.back")
        }
        Section(target.status == .suspended ? "donations.restoreQuestion" : "donations.suspendQuestion") {
            DonationFacts(recipient: target).accessibilityIdentifier("donations.target")
        }
        Section {
            PostTextField(title: "donations.reason", identifier: "donations.reason",
                          text: Binding { model.form.reason } set: { reason in model.edit { $0.reason = reason } },
                          axis: .vertical)
                .disabled(!model.writable)
            Button("donations.continue") {
                closeKeyboard()
                if let decision = model.form.decision { model.ask(decision) }
            }
            .disabled(!model.ready || !model.form.reasonValid)
            .accessibilityIdentifier("donations.continue")
        } footer: {
            Text("donations.reasonLimit \(AdminForm.longestReason)")
                .foregroundStyle(model.form.reason.isEmpty || model.form.reasonValid ? Color.secondary : .red)
        }
    }
}
