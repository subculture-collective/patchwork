import SwiftUI

/// The rooms and people of one group, and what the role the server gave this person lets them do about them.
/// The server checks every change again. Outcomes stay on screen after the controls for them are gone.
struct GroupAdminView: View {
    /// A change that is asked about first.
    private enum Ask {
        case role(GroupMember, String)
        case transfer(GroupMember)
        case remove(GroupMember)
        case revoke(SentInvitation)
        case closeRoom(GroupRoom)
    }

    @State private var model: GroupAdminModel
    @State private var asking: Ask?
    /// The conversation that was opened from here.
    @State private var chat: ChatTarget?
    @Environment(\.locale) private var locale
    @Environment(\.scenePhase) private var scenePhase
    private let member: Member

    init(member: Member, group: MemberGroup) {
        self.member = member
        _model = State(initialValue: GroupAdminModel(api: GroupsAPI(api: member.api, did: member.did),
                                                     groupID: group.id))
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
            roomsSection
            requestsSection
            membersSection
            inviteSection
            sentSection
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationDestination(item: $chat) { ChatScreen(member: member, target: $0) }
        .navigationTitle(Text(verbatim: model.data?.group.name ?? ""))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if model.busy { ProgressView().accessibilityLabel(Text("groups.loading")) }
            }
        }
        .task { await model.reload() }
        // What was open when the app was left may have been closed since.
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await model.reload() } }
        }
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

    private var roomsSection: some View {
        Section {
            notice(.closeRoom)
            if let group = model.data?.group {
                ForEach(group.rooms) { room in
                    VStack(alignment: .leading) {
                        Text(verbatim: room.name).font(.headline)
                        if room.linkedRequestUri != nil { Text("groups.linked") }
                        if room.status != "active" { copy(GroupsCopy.status(room.status)) }
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("groups.room.\(room.id)")
                    if group.status == "active" && room.status == "active" {
                        Button("chat.openRoom \(room.name)") { chat = .room(room.id) }
                            .accessibilityIdentifier("groups.chat.\(room.id)")
                    }
                    if group.canModerate && room.status == "active" {
                        Button("groups.closeRoom \(room.name)", role: .destructive) { asking = .closeRoom(room) }
                            .disabled(model.busy)
                            .accessibilityIdentifier("groups.closeRoom.\(room.id)")
                    }
                }
                if group.canModerate { roomForm }
            }
            notice(.newRoom)
        } header: {
            if model.data != nil { Text("groups.rooms") }
        } footer: {
            if model.data != nil { Text("groups.roomsAudience") }
        }
    }

    @ViewBuilder private var roomForm: some View {
        if let form = model.newRoom {
            TextField("groups.roomName", text: Binding { model.newRoom?.name ?? "" } set: { model.newRoom?.name = $0 })
                .disabled(model.busy)
                .accessibilityIdentifier("groups.roomName")
            Text("groups.nameLimit").font(.footnote)
            LinkedRequestPicker(requests: model.linkable,
                                link: Binding { model.newRoom?.link ?? "" } set: { model.newRoom?.link = $0 },
                                retry: { await model.loadLinkable() })
                .disabled(model.busy)
            Button("groups.addRoom") { Task { await model.createRoom() } }
                .disabled(model.busy || !form.complete)
                .accessibilityIdentifier("groups.addRoom")
            Button("groups.cancel") { model.newRoom = nil }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.newRoom.cancel")
        } else {
            Button("groups.createRoom") { Task { await model.startRoom() } }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.newRoom")
        }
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
                    if let conversation = request.conversationId {
                        Button("chat.openApplication \(name)") { chat = .conversation(conversation) }
                            .accessibilityIdentifier("groups.requestChat.\(request.id)")
                    }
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
        case .closeRoom(let room)?: Text("groups.closeTitle \(room.name)")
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
        case .closeRoom: Text("groups.closeRoomWarning")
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
        case .closeRoom(let room):
            Button("groups.closeRoomConfirm", role: .destructive) { Task { await model.closeRoom(room) } }
        }
    }

    @ViewBuilder private func notice(_ area: GroupsArea) -> some View {
        if let notice = model.notice, notice.area == area {
            copy(notice.message).accessibilityIdentifier("groups.notice.\(area)")
        }
    }

    private func copy(_ key: String) -> Text { Text(LocalizedStringKey(key)) }
}
