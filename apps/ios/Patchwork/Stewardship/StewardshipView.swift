import SwiftUI

/// The listings the person's organizations look after, and the claims the person submitted.
struct StewardshipView: View {
    @State private var model: StewardshipModel
    /// The stewardship being asked about before it is reconfirmed.
    @State private var asking: Stewardship?
    /// Moves on when the screen is read again, so that a date that passed reads as due.
    @State private var now = Date()
    @Environment(\.locale) private var locale
    @Environment(ListingEditing.self) private var editing
    private let member: Member
    private let repository = DiscoveryRepository.forThisApp()

    init(member: Member) {
        self.member = member
        _model = State(initialValue: StewardshipModel(member: member))
    }

    var body: some View {
        List {
            statusSection
            if let organizations = model.organizations {
                organizationSection(organizations)
                if let organization = model.selected, let holdings = model.holdings {
                    stewardedSection(organization, holdings)
                    if organization.canAdminister { assignSection(holdings) }
                }
            }
            if let claims = model.claims { claimsSection(claims) }
        }
        .navigationTitle(Text("stewardship.title"))
        .coveredInAppSwitcher(typed: false)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if model.busy { ProgressView().accessibilityLabel(Text("stewardship.loading")) }
            }
        }
        // Once, so that coming back does not erase what the last request said.
        .task { if model.organizations == nil { await model.reload() } }
        .onChange(of: model.busy) { now = Date() }
        // A refused save can mean that the role changed.
        .onChange(of: editing.changes) { Task { await model.reload() } }
        .alert(Text("stewardship.confirmTitle"), isPresented: confirming, presenting: asking) { item in
            Button("stewardship.reconfirm") { Task { await model.reconfirm(item) } }
            Button("stewardship.cancel", role: .cancel) {}
        } message: { item in
            Text("stewardship.confirmText \(model.name(of: item))")
        }
    }

    private var confirming: Binding<Bool> {
        Binding { asking != nil } set: { shown in
            if !shown { asking = nil }
        }
    }

    private var statusSection: some View {
        Section {
            if let notice = model.notice, !isShownBelow(notice.place) {
                Text(LocalizedStringKey(notice.message)).accessibilityIdentifier("stewardship.notice")
            }
            if let failure = model.loadFailure {
                Text(LocalizedStringKey(failure)).accessibilityIdentifier("stewardship.error")
            }
            Button("stewardship.refresh") { Task { await model.reload() } }
                .disabled(model.busy)
                .accessibilityIdentifier("stewardship.refresh")
        }
    }

    /// An outcome shows where its action was, unless that part of the screen is gone.
    private func isShownBelow(_ place: StewardshipPlace) -> Bool {
        switch place {
        case .top: false
        case .stewardship(let id): model.holdings?.stewardships.contains { $0.id == id } == true
        case .assign: model.holdings != nil && model.selected?.canAdminister == true
        }
    }

    @ViewBuilder private func notice(at place: StewardshipPlace) -> some View {
        if let notice = model.notice, notice.place == place {
            Text(LocalizedStringKey(notice.message)).accessibilityIdentifier("stewardship.notice")
        }
    }

    private func organizationSection(_ organizations: [MyOrganization]) -> some View {
        Section {
            if organizations.isEmpty {
                Text("organizations.none").accessibilityIdentifier("stewardship.noOrganizations")
            } else {
                Picker("stewardship.organization", selection: selection) {
                    ForEach(organizations) { Text(verbatim: $0.name).tag($0.id) }
                }
                .disabled(model.busy)
                .accessibilityIdentifier("stewardship.organization")
                if let role = model.selected?.role {
                    Text("organizations.role \(Text(LocalizedStringKey(OrganizationsCopy.role(role))))")
                }
            }
        }
    }

    private var selection: Binding<String> {
        Binding { model.selectedID ?? "" } set: { id in
            Task { await model.select(id) }
        }
    }

    private func stewardedSection(_ organization: MyOrganization, _ holdings: Holdings) -> some View {
        Section("stewardship.stewarded") {
            if holdings.stewardships.isEmpty {
                Text("stewardship.none").accessibilityIdentifier("stewardship.none")
            }
            ForEach(holdings.stewardships) { item in
                VStack(alignment: .leading, spacing: 6) {
                    Text(verbatim: model.name(of: item)).font(.headline)
                    standing(item).accessibilityIdentifier("stewardship.standing.\(item.id)")
                    if item.stewardDid == model.did { Text("stewardship.yours") }
                    notice(at: .stewardship(item.id))
                    if organization.canReconfirm(item, by: model.did) {
                        Button("stewardship.reconfirm") { asking = item }
                            // Otherwise a tap anywhere on the row presses it.
                            .buttonStyle(.borderless)
                            .disabled(model.busy)
                            .accessibilityIdentifier("stewardship.reconfirm.\(item.id)")
                    } else if ![StewardshipStanding.revoked, .unknown].contains(item.standing(now: now)) {
                        Text("stewardship.reconfirmForbidden").font(.footnote)
                    }
                }
            }
        }
    }

    private func standing(_ item: Stewardship) -> Text {
        let due = ResourceListing.day(item.reconfirmDueAt, utc: false, locale: locale)
            ?? String(localized: LocalizedStringResource("discovery.timeUnknown", locale: locale))
        return switch item.standing(now: now) {
        case .current: Text("stewardship.current \(due)")
        case .due: Text("stewardship.due \(due)")
        case .expired: Text("stewardship.expired \(due)")
        case .revoked: Text("stewardship.withdrawn")
        case .unknown: Text("stewardship.statusUnknown")
        }
    }

    private func assignSection(_ holdings: Holdings) -> some View {
        Section("stewardship.assign") {
            if holdings.resources.isEmpty {
                Text("stewardship.noResources")
            } else {
                Picker("stewardship.resource", selection: $model.resourceURI) {
                    Text("stewardship.chooseResource").tag("")
                    ForEach(holdings.resources) { resource in
                        if resource.hasSteward {
                            Text("stewardship.hasSteward \(resource.name)").tag(resource.uri)
                        } else {
                            Text(verbatim: resource.name).tag(resource.uri)
                        }
                    }
                }
                .disabled(model.busy)
                .accessibilityIdentifier("stewardship.resource")
                Picker("stewardship.steward", selection: $model.stewardDID) {
                    Text("stewardship.chooseSteward").tag("")
                    ForEach(model.stewards) { member in
                        let role = Text(LocalizedStringKey(OrganizationsCopy.role(member.role)))
                        if member.memberDid == model.did {
                            Text("stewardship.you \(role)").tag(member.memberDid)
                        } else {
                            Text("stewardship.line \(model.label(of: member.memberDid)) \(role)").tag(member.memberDid)
                        }
                    }
                }
                .disabled(model.busy)
                .accessibilityIdentifier("stewardship.steward")
                Button("stewardship.assignAction") { Task { await model.assign() } }
                    .disabled(!model.canAssign)
                    .accessibilityIdentifier("stewardship.assignAction")
            }
            notice(at: .assign)
        }
    }

    private func claimsSection(_ claims: [ResourceClaim]) -> some View {
        Section("stewardship.claims") {
            Text("stewardship.claimsTrack").font(.footnote)
            if claims.isEmpty { Text("stewardship.claimsEmpty").accessibilityIdentifier("claim.empty") }
            ForEach(claims) { claim in
                ClaimSummary(claim: claim)
                if claim.mayEdit {
                    Button("listingEditor.edit") { editing.open(claim.resourceURI, member: member) }
                        .accessibilityIdentifier("claim.edit.\(claim.id)")
                }
                NavigationLink("stewardship.viewResource") {
                    ResourceListingView(uri: claim.resourceURI, dataset: .all, repository: repository)
                }
                .accessibilityIdentifier("claim.view.\(claim.id)")
            }
        }
    }
}
