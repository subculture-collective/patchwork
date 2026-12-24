import SwiftUI

/// The signed-in person's groups, invitations and join requests, and the group behind a shared link.
struct GroupsView: View {
    /// A change that is asked about first.
    private enum Ask {
        case leave(MemberGroup)
        case close(MemberGroup)
    }

    @State private var model: GroupsModel
    @State private var asking: Ask?
    /// The conversation that was opened from here.
    @State private var chat: ChatTarget?
    @Environment(\.locale) private var locale
    /// One of the person's own groups that a link opened.
    @State private var own: MemberGroup?
    @State private var looked = false
    private let member: Member
    /// The group a link or notification names.
    private let opening: String?

    init(member: Member, opening: String? = nil) {
        self.member = member
        self.opening = opening
        _model = State(initialValue: GroupsModel(api: GroupsAPI(api: member.api, did: member.did)))
    }

    var body: some View {
        List {
            Section {
                notice(.load)
                Button("groups.refresh") { Task { await model.reload() } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.refresh")
            }
            if opening != nil { linkSection }
            groupsSection
            newGroupSection
            invitationsSection
            applicationsSection
            if opening == nil { linkSection }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationDestination(item: $chat) { ChatScreen(member: member, target: $0) }
        .navigationDestination(isPresented: Binding { own != nil } set: { if !$0 { own = nil } }) {
            if let own { GroupAdminView(member: member, group: own) }
        }
        .navigationTitle(Text("groups.title"))
        .coveredInAppSwitcher(typed: model.newGroup != nil || !(model.token + model.introduction).isEmpty)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if model.busy { ProgressView().accessibilityLabel(Text("groups.loading")) }
            }
        }
        .task {
            guard let opening, !looked else { return await model.reload() }
            looked = true
            own = await model.show(opening)
        }
        .alert(question, isPresented: confirming, presenting: asking) { ask in
            switch ask {
            case .leave(let group):
                Button("groups.leave", role: .destructive) { Task { await model.leave(group) } }
                Button("groups.stay", role: .cancel) {}
            case .close(let group):
                Button("groups.close", role: .destructive) { Task { await model.close(group) } }
                Button("groups.cancel", role: .cancel) {}
            }
        } message: { ask in
            switch ask {
            case .leave: Text("groups.leaveWarning")
            case .close: Text("groups.closeWarning")
            }
        }
    }

    private var confirming: Binding<Bool> {
        Binding { asking != nil } set: { shown in
            if !shown { asking = nil }
        }
    }

    private var question: Text {
        switch asking {
        case .leave?: Text("groups.leaveTitle")
        case .close(let group)?: Text("groups.closeTitle \(group.name)")
        case nil: Text(verbatim: "")
        }
    }

    private var groupsSection: some View {
        Section("groups.mine") {
            notice(.groups)
            notice(.closeGroup)
            if let groups = model.data?.groups {
                if groups.isEmpty { Text("groups.none").accessibilityIdentifier("groups.none") }
                ForEach(groups) { group in
                    DisclosureGroup {
                        if !group.description.isEmpty { Text(group.description) }
                        Text(group.purpose)
                        if group.status == "active" {
                            NavigationLink("groups.roomsAndMembers") { GroupAdminView(member: member, group: group) }
                                .accessibilityIdentifier("groups.members.\(group.id)")
                        }
                        if group.actorRole == "owner" { Text("groups.ownerCannotLeave") }
                        if group.canLeave {
                            Button("groups.leave", role: .destructive) { asking = .leave(group) }
                                .disabled(model.busy)
                        }
                        if group.canClose {
                            Button("groups.close", role: .destructive) { asking = .close(group) }
                                .disabled(model.busy)
                                .accessibilityIdentifier("groups.close.\(group.id)")
                        }
                    } label: {
                        VStack(alignment: .leading) {
                            Text(group.name).font(.headline)
                            Text("groups.roleStatus \(copy(GroupsCopy.role(group.actorRole))) \(copy(GroupsCopy.status(group.status)))")
                        }
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("groups.group.\(group.id)")
                    }
                }
            }
        }
    }

    private var newGroupSection: some View {
        Section {
            if let form = model.newGroup {
                Text("groups.trust")
                TextField("groups.name", text: field(\.name))
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.name")
                Text("groups.nameLimit").font(.footnote)
                TextField("groups.description", text: field(\.description), axis: .vertical)
                    .lineLimit(2...)
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.description")
                Text("groups.descriptionLimit").font(.footnote)
                TextField("groups.purpose", text: field(\.purpose), axis: .vertical)
                    .lineLimit(2...)
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.purpose")
                Text("groups.purposeLimit").font(.footnote)
                Picker("groups.visibility", selection: field(\.visibility)) {
                    Text("groups.visibilityPrivate").tag("private")
                    Text("groups.visibilityPublic").tag("public")
                }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.visibility")
                LinkedRequestPicker(requests: model.linkable, link: field(\.link),
                                    retry: { await model.loadLinkable() })
                    .disabled(model.busy)
                Button("groups.create") { Task { await model.createGroup() } }
                    .disabled(model.busy || !form.complete)
                    .accessibilityIdentifier("groups.create")
                Button("groups.cancel") { model.newGroup = nil }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.new.cancel")
            } else {
                Button("groups.create") { Task { await model.startGroup() } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.new")
            }
            notice(.newGroup)
        }
    }

    private func field(_ path: WritableKeyPath<GroupForm, String>) -> Binding<String> {
        Binding { model.newGroup?[keyPath: path] ?? "" } set: { model.newGroup?[keyPath: path] = $0 }
    }

    private var invitationsSection: some View {
        Section("groups.invitations") {
            if let invitations = model.data?.invitations {
                if invitations.isEmpty { Text("groups.noInvitations") }
                ForEach(invitations) { invitation in
                    VStack(alignment: .leading) {
                        Text(invitation.groupName).font(.headline)
                        Text("groups.invitedBy \(model.name(of: invitation.invitedByDid)) \(copy(GroupsCopy.role(invitation.role))) \(DiscoveryCopy.time(invitation.expiresAt, locale))")
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("groups.invitation.\(invitation.id)")
                }
            }
            Text("groups.tokenHelp")
            TextField("groups.token", text: $model.token)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(model.busy)
                .accessibilityIdentifier("groups.token")
            Button("groups.accept") { Task { await model.respond(accept: true) } }
                .disabled(model.busy || isBlank(model.token))
                .accessibilityIdentifier("groups.accept")
            Button("groups.decline") { Task { await model.respond(accept: false) } }
                .disabled(model.busy || isBlank(model.token))
                .accessibilityIdentifier("groups.decline")
            notice(.invitation)
        }
    }

    private var applicationsSection: some View {
        Section("groups.applications") {
            notice(.applications)
            if let applications = model.data?.applications {
                if applications.isEmpty { Text("groups.noApplications") }
                ForEach(applications) { application in
                    VStack(alignment: .leading) {
                        Text(application.groupName).font(.headline)
                        if let introduction = application.introduction { Text(introduction) }
                        copy(GroupsCopy.application(application.status))
                        if application.status == "pending" {
                            Text("groups.expires \(DiscoveryCopy.time(application.expiresAt, locale))")
                        }
                    }
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("groups.application.\(application.id)")
                    if application.status == "pending" {
                        if let conversation = application.conversationId {
                            Button("chat.openApplication \(application.groupName)") { chat = .conversation(conversation) }
                                .accessibilityIdentifier("groups.requestChat.\(application.id)")
                        }
                        Button("groups.withdraw") { Task { await model.withdraw(application) } }
                            .disabled(model.busy)
                            .accessibilityIdentifier("groups.withdraw.\(application.id)")
                    }
                }
            }
        }
    }

    private var linkSection: some View {
        Section("groups.linkHeading") {
            TextField("groups.link", text: Binding { model.link } set: { model.edit(link: $0) })
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.search)
                .onSubmit { Task { await model.find() } }
                .disabled(model.busy)
                .accessibilityIdentifier("groups.link")
            Button("groups.find") { Task { await model.find() } }
                .disabled(model.busy || isBlank(model.link))
                .accessibilityIdentifier("groups.find")
            notice(.link)
            if let group = model.found { publicGroup(group) }
        }
    }

    @ViewBuilder private func publicGroup(_ group: PublicGroup) -> some View {
        Text(group.name).font(.title3).accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("groups.found")
        Text(group.purpose)
        if !group.description.isEmpty { Text(group.description) }
        Text("groups.memberCount \(group.memberCount)")
        // Without knowing what this person already has, applying is not offered.
        if let data = model.data {
            if data.groups.contains(where: { $0.id == group.id }) {
                Text("groups.alreadyMember").accessibilityIdentifier("groups.member")
            } else if data.applications.contains(where: { $0.groupId == group.id && $0.status == "pending" }) {
                Text("groups.joinPending").accessibilityIdentifier("groups.pending")
            } else {
                Text("groups.joinPrivacy")
                TextField("groups.introduction", text: Binding { model.introduction } set: { model.edit(introduction: $0) },
                          axis: .vertical)
                    .lineLimit(3...)
                    .disabled(model.busy)
                    .accessibilityIdentifier("groups.introduction")
                Text("groups.joinLifetime")
                Button("groups.apply") { Task { await model.apply() } }
                    .disabled(model.busy || isBlank(model.introduction))
                    .accessibilityIdentifier("groups.apply")
            }
        }
    }

    @ViewBuilder private func notice(_ area: GroupsArea) -> some View {
        if let notice = model.notice, notice.area == area {
            copy(notice.message).accessibilityIdentifier("groups.notice.\(area)")
        }
    }

    private func copy(_ key: String) -> Text { Text(LocalizedStringKey(key)) }

    private func isBlank(_ text: String) -> Bool { text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
}
