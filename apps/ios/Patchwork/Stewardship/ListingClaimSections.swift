import SwiftUI

/// Claiming a public listing, from its page. Who may claim is the server's decision.
struct ListingClaimSections: View {
    /// The listing's claim status, as the server sent it.
    let status: String
    /// Nil when nobody is signed in.
    let model: ClaimModel?

    var body: some View {
        Section {
            if status != "claimed" && status != "unclaimed" {
                Text("stewardship.claimUnknown").accessibilityIdentifier("claim.unknown")
            }
            if let model {
                ClaimRows(status: status, model: model)
            } else if status == "unclaimed" {
                Text("stewardship.signIn").accessibilityIdentifier("claim.signIn")
            }
        }
    }
}

private struct ClaimRows: View {
    let status: String
    @Bindable var model: ClaimModel
    @Environment(ListingEditing.self) private var editing

    var body: some View {
        if let notice = model.notice {
            Text(LocalizedStringKey(notice)).accessibilityIdentifier("claim.notice")
        }
        if let failure = model.loadFailure {
            Text(LocalizedStringKey(failure)).accessibilityIdentifier("claim.error")
            Button("stewardship.retry") { Task { await model.load() } }
                .accessibilityIdentifier("claim.retry")
        } else if let claims = model.claims {
            ForEach(claims) { ClaimSummary(claim: $0) }
            if status == "claimed" {
                if !claims.contains(where: { $0.status == "approved" }) {
                    Text("stewardship.taken").accessibilityIdentifier("claim.taken")
                }
                Text("stewardship.manageHint")
                if claims.contains(where: \.mayEdit) {
                    Button("listingEditor.edit") { editing.open(model.uri, member: model.member) }
                        .accessibilityIdentifier("claim.edit")
                }
            } else if status == "unclaimed" && !model.taken {
                if model.formOpen {
                    form
                } else {
                    Button("stewardship.claim") { Task { await model.openForm() } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("claim.start")
                }
            }
        } else {
            ProgressView { Text("stewardship.loading") }
        }
    }

    @ViewBuilder private var form: some View {
        Text("stewardship.representative").accessibilityIdentifier("claim.representative")
        if model.organizations == nil {
            ProgressView { Text("stewardship.loading") }
        } else if model.choices.isEmpty {
            Text(model.manages ? LocalizedStringKey("stewardship.allPending") : "stewardship.join")
                .accessibilityIdentifier("claim.none")
        } else {
            Picker("stewardship.organization", selection: $model.organizationID) {
                ForEach(model.choices) { Text(verbatim: $0.name).tag($0.id) }
            }
            .disabled(model.busy)
            .accessibilityIdentifier("claim.organization")
            PostTextField(title: "stewardship.evidence", text: $model.evidence, axis: .vertical)
                .disabled(model.busy)
                .accessibilityIdentifier("claim.evidence")
            Text("stewardship.evidenceLimit \(ClaimModel.evidenceMinimum) \(ClaimModel.evidenceLimit)")
                .font(.footnote)
            Text("stewardship.evidenceHelp").font(.footnote)
            Button("stewardship.submit") { Task { await model.submit() } }
                .disabled(!model.canSubmit)
                .accessibilityIdentifier("claim.submit")
        }
        Button("stewardship.cancel", role: .cancel) { model.closeForm() }
            .disabled(model.busy)
            .accessibilityIdentifier("claim.cancel")
    }
}

/// One claim: whose, where it stands and why.
struct ClaimSummary: View {
    let claim: ResourceClaim

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("stewardship.line \(claim.organizationName) \(Text(LocalizedStringKey(StewardshipCopy.status(claim.status))))")
            if let reason = claim.reason, !reason.isEmpty { Text("stewardship.reason \(reason)") }
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("claim.row.\(claim.id)")
    }
}
