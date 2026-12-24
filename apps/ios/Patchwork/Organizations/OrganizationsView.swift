import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// The signed-in person's organizations, and the forms to join one or create one. Searching and public
/// profiles are on the Browse tab, which needs no account.
struct OrganizationsView: View {
    @State private var model: OrganizationsModel

    init(member: Member) {
        _model = State(initialValue: OrganizationsModel(api: OrganizationsAPI(api: member.api)))
    }

    var body: some View {
        List {
            OrganizationsStatus(model: model)
            mineSection
            joinSection
            createSection
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("organizations.title"))
        .coveredInAppSwitcher()
        .toolbar { OrganizationsProgress(busy: model.busy) }
        // Once, so that coming back does not erase what the last request said.
        .task { if model.organizations == nil && model.openID == nil { await model.reload() } }
        .navigationDestination(item: opened) { _ in OrganizationView(model: model) }
    }

    private var opened: Binding<String?> {
        Binding { model.openID } set: { id in
            if id == nil { model.close() }
        }
    }

    private var mineSection: some View {
        Section("organizations.mine") {
            if let organizations = model.organizations {
                if organizations.isEmpty { Text("organizations.none").accessibilityIdentifier("organizations.none") }
                ForEach(organizations) { organization in
                    Button { Task { await model.open(organization.id) } } label: {
                        HStack {
                            VStack(alignment: .leading) {
                                Text(verbatim: organization.name).font(.headline)
                                Text("organizations.role \(Text(LocalizedStringKey(OrganizationsCopy.role(organization.role))))")
                            }
                            Spacer()
                            Image(systemName: "chevron.forward").foregroundStyle(.secondary).accessibilityHidden(true)
                        }
                    }
                    .foregroundStyle(.primary)
                    .disabled(model.busy)
                    .accessibilityIdentifier("organizations.row.\(organization.id)")
                }
            }
        }
    }

    private var joinSection: some View {
        Section("organizations.join") {
            // A secure field: the keyboard does not learn or suggest the code, which works like a password.
            SecureField("organizations.token", text: $model.token)
                .textContentType(.oneTimeCode)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(model.busy)
                .accessibilityIdentifier("organizations.token")
            Button("organizations.accept") { Task { await model.accept() } }
                .disabled(model.busy || model.token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .accessibilityIdentifier("organizations.accept")
            OrganizationsNoticeRow(model: model, area: .join)
        }
    }

    private var createSection: some View {
        Section("organizations.create") {
            TextField("organizations.name", text: $model.name)
                .disabled(model.busy)
                .accessibilityIdentifier("organizations.name")
            Text("organizations.nameLimit \(OrganizationsModel.nameLimit)").font(.footnote)
            TextField("organizations.about", text: $model.about, axis: .vertical)
                .lineLimit(3...)
                .disabled(model.busy)
                .accessibilityIdentifier("organizations.about")
            Text("organizations.aboutLimit \(OrganizationsModel.aboutLimit)").font(.footnote)
            Button("organizations.createAction") { Task { await model.create() } }
                .disabled(model.busy || !model.canCreate)
                .accessibilityIdentifier("organizations.create")
            OrganizationsNoticeRow(model: model, area: .create)
        }
    }
}

/// One organization the person belongs to: its public facts, its members and, for those allowed, invitations.
private struct OrganizationView: View {
    @Bindable var model: OrganizationsModel
    @State private var removing: OrganizationMember?
    @State private var copied = false
    @Environment(\.locale) private var locale

    init(model: OrganizationsModel) {
        self.model = model
    }

    var body: some View {
        List {
            OrganizationsStatus(model: model)
            if let organization = model.opened {
                profileSection(organization)
                membersSection(organization)
                // Also shown to someone who just lost the role, to say why the invitation was not made.
                if organization.canAdminister || model.code != nil || model.notice?.area == .invite {
                    invitationSection(organization)
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("organizations.title"))
        .coveredInAppSwitcher()
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { OrganizationsProgress(busy: model.busy) }
        // The lookup starts once typing pauses.
        .task(id: model.invitee) {
            do { try await Task.sleep(for: .milliseconds(450)) } catch { return }
            await model.lookUp()
        }
        .onChange(of: model.code) { copied = false }
        .alert(removalTitle, isPresented: confirmingRemoval, presenting: removing) { member in
            Button("organizations.remove \(model.label(of: member.memberDid))", role: .destructive) {
                Task { await model.remove(member) }
            }
            Button("organizations.cancel", role: .cancel) {}
        } message: { _ in
            Text("organizations.removeWarning")
        }
    }

    private var removalTitle: Text {
        Text("organizations.removeTitle \(model.label(of: removing?.memberDid ?? "")) \(model.opened?.name ?? "")")
    }

    private var confirmingRemoval: Binding<Bool> {
        Binding { removing != nil } set: { shown in
            if !shown { removing = nil }
        }
    }

    private func profileSection(_ organization: MyOrganization) -> some View {
        Section {
            Text(verbatim: organization.name).font(.title2).accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("organizations.name.shown")
            if !organization.description.isEmpty { Text(verbatim: organization.description) }
            Text(DiscoveryCopy.provenance(organization.origin)).font(.footnote)
            if let url = organization.sourceURL { Link("organizations.source", destination: url) }
            if let provenance = organization.provenance {
                Text("discovery.verified \(DiscoveryCopy.time(provenance.lastVerifiedAt, locale))").font(.footnote)
            }
            // The server's own wording, shown as it is.
            if !organization.nonEndorsementLabel.isEmpty {
                Text(verbatim: organization.nonEndorsementLabel).font(.footnote)
            }
            Text("organizations.role \(copy(OrganizationsCopy.role(organization.role)))")
                .accessibilityIdentifier("organizations.role")
        }
    }

    private func membersSection(_ organization: MyOrganization) -> some View {
        Section("organizations.members") {
            OrganizationsNoticeRow(model: model, area: .members)
            if let roster = model.roster, roster.organizationID == organization.id {
                ForEach(roster.members) { member in
                    let account = model.label(of: member.memberDid)
                    Text("organizations.memberLine \(account) \(copy(OrganizationsCopy.role(member.role)))")
                        .accessibilityIdentifier("organizations.member.\(member.memberDid)")
                    if organization.canManage(member) {
                        Picker("organizations.roleFor \(account)", selection: role(of: member)) {
                            ForEach(organization.assignableRoles, id: \.self) { role in
                                copy(OrganizationsCopy.role(role)).tag(role)
                            }
                        }
                        .disabled(model.busy)
                        .accessibilityIdentifier("organizations.role.\(member.memberDid)")
                        Button("organizations.remove \(account)", role: .destructive) { removing = member }
                            .disabled(model.busy)
                            .accessibilityIdentifier("organizations.remove.\(member.memberDid)")
                    }
                }
            }
        }
    }

    private func role(of member: OrganizationMember) -> Binding<String> {
        Binding { member.role } set: { role in
            Task { await model.changeRole(member, to: role) }
        }
    }

    private func invitationSection(_ organization: MyOrganization) -> some View {
        Section("organizations.invite") {
            // The form needs a member list that could be read. A new code stays in view without one,
            // because the server shows it only once.
            if organization.canAdminister && model.roster != nil { invitationForm }
            OrganizationsNoticeRow(model: model, area: .invite)
            if let code = model.code { invitationCode(code) }
        }
    }

    @ViewBuilder private var invitationForm: some View {
        Text("organizations.inviteeHint")
        TextField("organizations.invitee", text: Binding { model.invitee } set: { model.edit(invitee: $0) })
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .disabled(model.busy)
            .accessibilityIdentifier("organizations.invitee")
        if let found = model.found {
            let account = found.handle.map { "@\($0)" } ?? found.did
            Text("organizations.found \(account)")
                .accessibilityIdentifier("organizations.lookup")
        } else if let lookup = model.lookup {
            copy(lookup).accessibilityIdentifier("organizations.lookup")
        }
        Picker("organizations.inviteRole", selection: $model.inviteRole) {
            ForEach(invitationRoles, id: \.self) { role in copy(OrganizationsCopy.role(role)).tag(role) }
        }
        .disabled(model.busy)
        .accessibilityIdentifier("organizations.inviteRole")
        Button("organizations.createInvitation") { Task { await model.invite() } }
            .disabled(model.busy || model.found == nil)
            .accessibilityIdentifier("organizations.invite")
    }

    /// Shown as text that cannot be selected, so the only way to copy it keeps it on this phone.
    @ViewBuilder private func invitationCode(_ code: String) -> some View {
        Text("organizations.oneTimeToken").font(.headline)
        Text(verbatim: code).font(.body.monospaced()).accessibilityIdentifier("organizations.code")
        Button {
            UIPasteboard.general.setItems([[UTType.plainText.identifier: code]], options: [.localOnly: true])
            copied = true
        } label: {
            Text(copied ? LocalizedStringKey("organizations.copied") : "organizations.copy")
        }
        .accessibilityIdentifier("organizations.copy")
    }

    private func copy(_ key: String) -> Text { Text(LocalizedStringKey(key)) }
}

/// What the last request said about the screen as a whole, and a way to read the server again.
private struct OrganizationsStatus: View {
    let model: OrganizationsModel

    var body: some View {
        Section {
            OrganizationsNoticeRow(model: model, area: .top)
            if let failure = model.loadFailure {
                Text(LocalizedStringKey(failure)).accessibilityIdentifier("organizations.error")
            }
            Button("organizations.refresh") { Task { await model.reload() } }
                .disabled(model.busy)
                .accessibilityIdentifier("organizations.refresh")
        }
    }
}

private struct OrganizationsNoticeRow: View {
    let model: OrganizationsModel
    let area: OrganizationsArea

    var body: some View {
        if let notice = model.notice, notice.area == area {
            Text(LocalizedStringKey(notice.message)).accessibilityIdentifier("organizations.notice.\(area)")
        }
    }
}

private struct OrganizationsProgress: ToolbarContent {
    let busy: Bool

    var body: some ToolbarContent {
        ToolbarItem(placement: .topBarTrailing) {
            if busy { ProgressView().accessibilityLabel(Text("organizations.loading")) }
        }
    }
}
