import SwiftUI

/// The people of one group, and what the role the server gave this person lets them do about it. The server
/// checks every change again. Outcomes stay on screen after the controls for them are gone.
struct GroupAdminView: View {
    /// A change that is asked about first.
    private enum Ask {
        case role(GroupMember, String)
        case transfer(GroupMember)
        case remove(GroupMember)
        case revoke(SentInvitation)
    }

    @State private var model: GroupAdminModel
    @State private var asking: Ask?
    @Environment(\.locale) private var locale
    private let title: String

    init(member: Member, group: MemberGroup) {
        _model = State(initialValue: GroupAdminModel(api: GroupsAPI(api: member.api, did: member.did),
                                                     groupID: group.id))
        title = group.name
    }

    var body: some View {
        List {
            Section {
                notice(.load)
                notice(.groups)
                Button("groups.refresh") { Task { await model.reload() } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.admin.refresh")
            }
            requestsSection
            membersSection
            inviteSection
            sentSection
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text(verbatim: title))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if model.busy { ProgressView().accessibilityLabel(Text("groups.loading")) }
            }
        }
        .task { await model.reload() }
        .task(id: model.invitee) { await model.lookUp() }
        .onDisappear { model.forgetToken() }
        .alert(question, isPresented: confirming, presenting: asking) { ask in
            confirmation(ask)
            Button("groups.cancel", role: .cancel) {}
        } message: { ask in
            warning(ask)
        }
        .coveredInAppSwitcher()
    }

    private var requestsSection: some View {
        Section {
            notice(.requests)
            if let data = model.data, data.group.canModerate {
                if data.requests.isEmpty {
                    Text("groups.noRequests").accessibilityIdentifier("groups.noRequests")
                } else {
                    Text("groups.joinPrivacy")
                }
                ForEach(data.requests) { request in
                    let name = model.name(of: request.requesterDid)
                    VStack(alignment: .leading) {
                        Text(verbatim: name).font(.headline)
                        if let introduction = request.introduction { Text(verbatim: introduction) }
                        Text("groups.expires \(DiscoveryCopy.time(request.expiresAt, locale))")
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("groups.request.\(request.id)")
                    Button("groups.approve \(name)") { Task { await model.decide(request, approve: true) } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("groups.approve.\(request.id)")
                    Button("groups.refuse \(name)") { Task { await model.decide(request, approve: false) } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("groups.refuse.\(request.id)")
                }
            }
        } header: {
            if model.data?.group.canModerate == true { Text("groups.requests") }
        }
    }

    private var membersSection: some View {
        Section {
            notice(.members)
            if let group = model.data?.group {
                ForEach(group.members) { person in
                    if person.did != model.did && (group.canManage(person) || group.canRemove(person)) {
                        DisclosureGroup {
                            actions(for: person, in: group)
                        } label: {
                            row(person)
                        }
                    } else {
                        row(person)
                    }
                }
            }
        } header: {
            if model.data != nil { Text("groups.members") }
        }
    }

    private func row(_ person: GroupMember) -> some View {
        VStack(alignment: .leading) {
            if person.did == model.did {
                Text("groups.you").font(.headline)
            } else {
                Text(verbatim: model.name(of: person.did)).font(.headline)
            }
            copy(GroupsCopy.role(person.role))
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("groups.person.\(person.did)")
    }

    @ViewBuilder private func actions(for person: GroupMember, in group: MemberGroup) -> some View {
        let name = model.name(of: person.did)
        if group.canManage(person) {
            if person.role == "moderator" {
                Button("groups.demote \(name)") { asking = .role(person, "member") }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.demote.\(person.did)")
            } else {
                Button("groups.promote \(name)") { asking = .role(person, "moderator") }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.promote.\(person.did)")
            }
            Button("groups.transfer \(name)") { asking = .transfer(person) }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.transfer.\(person.did)")
        }
        if group.canRemove(person) {
            Button("groups.remove \(name)", role: .destructive) { asking = .remove(person) }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.remove.\(person.did)")
        }
    }

    private var inviteSection: some View {
        Section {
            notice(.invite)
            if let group = model.data?.group, group.canModerate { inviteForm(group) }
            // The token is shown only once, so it stays even if this person's role has just changed.
            if let issued = model.issued {
                Text("groups.tokenFor \(model.name(of: issued.inviteeDid))")
                Text("groups.tokenOnce")
                Text(verbatim: issued.token).accessibilityIdentifier("groups.code")
                ShareLink(item: issued.token) { Text("groups.shareToken") }
                    .accessibilityIdentifier("groups.share")
            }
        } header: {
            if model.data?.group.canModerate == true { Text("groups.inviteHeading") }
        }
    }

    @ViewBuilder private func inviteForm(_ group: MemberGroup) -> some View {
        Text("groups.inviteeHint")
        TextField("groups.invitee", text: Binding { model.invitee } set: { model.edit(invitee: $0) })
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .submitLabel(.done)
            .disabled(model.busy)
            .accessibilityIdentifier("groups.invitee")
        if let account = model.account {
            Text("groups.lookupFound \(account.handle ?? shortDID(account.did))")
                .accessibilityIdentifier("groups.lookup")
        } else if let lookup = model.lookup {
            copy(lookup).accessibilityIdentifier("groups.lookup")
        }
        Picker("groups.inviteRole", selection: $model.role) {
            ForEach(group.invitableRoles, id: \.self) { role in
                copy(GroupsCopy.role(role)).tag(role)
            }
        }
        .disabled(model.busy)
        .accessibilityIdentifier("groups.inviteRole")
        Button("groups.invite") { Task { await model.invite() } }
            .disabled(model.busy || model.account == nil)
            .accessibilityIdentifier("groups.invite")
    }

    private var sentSection: some View {
        Section {
            notice(.sent)
            if let data = model.data, data.group.canModerate {
                if data.sent.isEmpty { Text("groups.noOutgoing").accessibilityIdentifier("groups.noOutgoing") }
                ForEach(data.sent) { invitation in
                    let name = model.name(of: invitation.inviteeDid)
                    VStack(alignment: .leading) {
                        Text(verbatim: name).font(.headline)
                        copy(GroupsCopy.role(invitation.role))
                        Text("groups.expires \(DiscoveryCopy.time(invitation.expiresAt, locale))")
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("groups.sent.\(invitation.id)")
                    Button("groups.revoke \(name)", role: .destructive) { asking = .revoke(invitation) }
                        .disabled(model.busy)
                        .accessibilityIdentifier("groups.revoke.\(invitation.id)")
                }
            }
        } header: {
            if model.data?.group.canModerate == true { Text("groups.outgoing") }
        }
    }

    private var confirming: Binding<Bool> {
        Binding { asking != nil } set: { shown in
            if !shown { asking = nil }
        }
    }

    /// Names the person.
    private var question: Text {
        switch asking {
        case .role(let person, let role)?:
            role == "moderator" ? Text("groups.promoteTitle \(model.name(of: person.did))")
                : Text("groups.demoteTitle \(model.name(of: person.did))")
        case .transfer(let person)?: Text("groups.transferTitle \(model.name(of: person.did))")
        case .remove(let person)?: Text("groups.removeTitle \(model.name(of: person.did))")
        case .revoke(let invitation)?: Text("groups.revokeTitle \(model.name(of: invitation.inviteeDid))")
        case nil: Text(verbatim: "")
        }
    }

    /// Says what changes.
    private func warning(_ ask: Ask) -> Text {
        switch ask {
        case .role(_, let role):
            role == "moderator" ? Text("groups.promoteWarning") : Text("groups.demoteWarning")
        case .transfer: Text("groups.transferWarning")
        case .remove: Text("groups.removeWarning")
        case .revoke: Text("groups.revokeWarning")
        }
    }

    @ViewBuilder private func confirmation(_ ask: Ask) -> some View {
        switch ask {
        case .role(let person, let role):
            let promoting = role == "moderator"
            Button(LocalizedStringKey(promoting ? "groups.promoteConfirm" : "groups.demoteConfirm")) {
                Task { await model.changeRole(person, to: role) }
            }
        case .transfer(let person):
            Button("groups.transferConfirm", role: .destructive) { Task { await model.transfer(to: person) } }
        case .remove(let person):
            Button("groups.removeConfirm", role: .destructive) { Task { await model.remove(person) } }
        case .revoke(let invitation):
            Button("groups.revokeConfirm", role: .destructive) { Task { await model.revoke(invitation) } }
        }
    }

    @ViewBuilder private func notice(_ area: GroupsArea) -> some View {
        if let notice = model.notice, notice.area == area {
            copy(notice.message).accessibilityIdentifier("groups.notice.\(area)")
        }
    }

    private func copy(_ key: String) -> Text { Text(LocalizedStringKey(key)) }
}
