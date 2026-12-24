import SwiftUI

/// Applying for verification, renewing, appealing and asking for an exact address to be shown.
struct VerificationView: View {
    @State private var model: VerificationModel
    @State private var lostPhoto = false
    private let member: Member

    init(member: Member) {
        self.member = member
        _model = State(initialValue: VerificationModel(member: member))
    }

    var body: some View {
        List {
            statusSection
            if let record = model.record {
                applications(record)
                application
                addressForm
                if !record.addresses.isEmpty { addresses(record.addresses) }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("verification.title"))
        .navigationBarTitleDisplayMode(.inline)
        // Evidence notes and an address are not left in the app switcher's picture.
        .coveredInAppSwitcher()
        // Decisions, roles, dates and files can have changed since the screen was last shown.
        .task {
            if CameraNote.onThisPhone.takeLost() { lostPhoto = true }
            await model.reload()
        }
        .onChange(of: scope) { Task { await model.scopeChanged() } }
        .onDisappear { model.forgetAddress() }
    }

    /// What is chosen, for which listings may have to be read.
    private var scope: [String] {
        [model.draft.subject.rawValue, model.draft.organizationID, model.address.organizationID]
    }

    // MARK: Status

    private var statusSection: some View {
        Section {
            Text("verification.description")
            if lostPhoto {
                Text("verification.photoLost").accessibilityIdentifier("verification.photoLost")
            }
            notice(at: .top)
            if let failure = model.loadFailure {
                Text(LocalizedStringKey(failure)).accessibilityIdentifier("verification.error")
            }
            if model.busy { ProgressView("verification.loading") }
            Button("verification.refresh") { Task { await model.reload() } }
                .disabled(model.busy)
                .accessibilityIdentifier("verification.refresh")
        }
    }

    @ViewBuilder private func notice(at area: VerificationModel.Area) -> some View {
        if let notice = model.notice, notice.area == area {
            Text(LocalizedStringKey(notice.message)).accessibilityIdentifier("verification.notice")
        }
    }

    @ViewBuilder private func applications(_ record: VerificationRecord) -> some View {
        Section("verification.applications") {
            if record.applications.isEmpty {
                Text("verification.none").accessibilityIdentifier("verification.none")
            }
        }
        ForEach(record.applications) { item in
            Section {
                summary(item)
                decision(item, record)
                notice(at: .appeal(item.id))
                if model.canRenew(item) {
                    Button("verification.renew") { Task { await model.renew(item) } }
                        .accessibilityIdentifier("verification.renew")
                }
                if model.appealing == item.id {
                    appealForm
                } else if record.canAppeal(item) {
                    Button("verification.appealStart") { model.startAppeal(item) }
                        .accessibilityIdentifier("verification.appeal")
                }
            }
            .disabled(model.busy)
        }
    }

    private func summary(_ item: VerificationApplication) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(LocalizedStringKey(VerificationCopy.subject(item.subject))).font(.headline)
            if let id = item.organizationId {
                if item.subject == .resource {
                    Text(verbatim: model.listingName(item.subjectRef, in: id))
                }
                Text(verbatim: model.organizationName(id))
            }
            Text(LocalizedStringKey(VerificationCopy.status(item.status))).bold()
            if let sent = PublicTime.date(item.submittedAt) {
                Text("verification.sent \(Text(sent, format: .dateTime.day().month().year()))")
            }
            if let expires = item.expiresAt.flatMap(PublicTime.date) {
                if item.status == "approved" {
                    Text("verification.expires \(Text(expires, format: .dateTime.day().month().year()))")
                } else if item.status == "expired" {
                    Text("verification.expiredOn \(Text(expires, format: .dateTime.day().month().year()))")
                }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("verification.application")
    }

    /// What can be known about a decision. The server does not say why an application was decided as it was.
    @ViewBuilder private func decision(_ item: VerificationApplication, _ record: VerificationRecord) -> some View {
        if ["pending", "under-review"].contains(item.status) {
            Text("verification.waiting").font(.footnote)
        }
        if ["denied", "revoked"].contains(item.status) {
            Text("verification.noReason").font(.footnote)
        }
        ForEach(Array(record.appeals.filter { $0.applicationId == item.id }.enumerated()), id: \.offset) { _, appeal in
            Text("verification.appealStatus \(Text(LocalizedStringKey(VerificationCopy.status(appeal.status))))")
            if let note = appeal.resolutionNote, !note.isEmpty {
                Text("verification.appealAnswer \(note)")
            }
        }
    }

    @ViewBuilder private var appealForm: some View {
        PostTextField(title: "verification.appealReason", text: $model.appealReason, axis: .vertical)
            .accessibilityIdentifier("verification.appealReason")
        limit(model.appealReason, VerificationModel.textLimit)
        Button("verification.appealSubmit") { Task { await model.sendAppeal() } }
            .disabled(!model.canSendAppeal)
            .accessibilityIdentifier("verification.appealSubmit")
        Button("verification.cancel") { model.startAppeal(nil) }
            .accessibilityIdentifier("verification.appealCancel")
    }

    // MARK: Applying

    private var application: some View {
        Section("verification.apply") {
            if model.isRenewal {
                Text("verification.renewing").accessibilityIdentifier("verification.renewing")
            }
            Picker("verification.subject", selection: $model.draft.subject) {
                ForEach(model.subjects) { Text(LocalizedStringKey(VerificationCopy.subject($0))).tag($0) }
            }
            .accessibilityIdentifier("verification.subject")
            if !model.subjects.contains(.organization) || !model.subjects.contains(.resource) {
                Text("verification.needsRole").font(.footnote)
            }
            if model.draft.subject != .volunteer {
                scopePickers(subject: model.draft.subject, organization: $model.draft.organizationID,
                             listing: $model.draft.resourceURI, identifier: "verification")
            }
            PostTextField(title: "verification.label", text: $model.draft.label)
                .accessibilityIdentifier("verification.label")
            limit(model.draft.label, VerificationModel.labelLimit)
            PostTextField(title: "verification.issuer", text: $model.draft.issuer)
                .accessibilityIdentifier("verification.issuer")
            limit(model.draft.issuer, VerificationModel.issuerLimit)
            evidence
            PostTextField(title: "verification.notes", text: $model.draft.notes, axis: .vertical)
                .accessibilityIdentifier("verification.notes")
            limit(model.draft.notes, VerificationModel.textLimit)
            Button("verification.submit") { Task { await model.apply() } }
                .disabled(!model.canApply)
                .accessibilityIdentifier("verification.submit")
            notice(at: .form)
        }
        .disabled(model.busy)
    }

    @ViewBuilder private var evidence: some View {
        NavigationLink("verification.files") { PrivateFilesView(member: member, purpose: .evidence) }
            .accessibilityIdentifier("verification.files")
        if let code = model.filesFailure {
            Text("verification.filesUnread")
            Text(FileCopy.failure(code))
        } else {
            Picker("verification.file", selection: $model.draft.attachmentID) {
                Text("verification.noFile").tag("")
                ForEach(model.readyFiles) { Text(verbatim: $0.filename).tag($0.id) }
            }
            .accessibilityIdentifier("verification.file")
            if model.hasUncheckedFiles {
                Text("verification.filesPending").font(.footnote).accessibilityIdentifier("verification.filesPending")
            }
        }
    }

    @ViewBuilder private func scopePickers(subject: VerificationSubject, organization: Binding<String>,
                                           listing: Binding<String>, identifier: String) -> some View {
        Picker("verification.organizationChoice", selection: organization) {
            Text("verification.chooseOrganization").tag("")
            ForEach(model.organizations(for: subject)) { Text(verbatim: $0.name).tag($0.id) }
        }
        .accessibilityIdentifier(identifier + ".organization")
        if subject == .resource, let found = model.listings(in: organization.wrappedValue) {
            if found.isEmpty {
                Text("verification.noListings")
            } else {
                Picker("verification.listing", selection: listing) {
                    Text("verification.chooseListing").tag("")
                    ForEach(found) { Text(verbatim: $0.name).tag($0.uri) }
                }
                .accessibilityIdentifier(identifier + ".listing")
            }
        }
    }

    @ViewBuilder private func limit(_ text: String, _ most: Int) -> some View {
        if !VerificationModel.fits(text, most) {
            Text("verification.tooLong \(most)").font(.footnote).foregroundStyle(.red)
        }
    }

    // MARK: Exact address

    private var addressForm: some View {
        Section("verification.address") {
            Text("verification.addressHelp")
            Text("verification.addressPublic").bold().accessibilityIdentifier("verification.address.warning")
            if model.organizations(for: .resource).isEmpty {
                Text("verification.addressNeedsSteward")
            } else {
                scopePickers(subject: .resource, organization: $model.address.organizationID,
                             listing: $model.address.resourceURI, identifier: "verification.address")
                // Without a listing to ask for there is no reason to type an address.
                if !model.address.resourceURI.isEmpty { addressFields }
            }
            notice(at: .address)
        }
        .disabled(model.busy)
    }

    @ViewBuilder private var addressFields: some View {
        Group {
            PostTextField(title: "verification.street", text: $model.address.street)
                .accessibilityIdentifier("verification.address.street")
            limit(model.address.street, VerificationModel.streetLimit)
            PostTextField(title: "verification.latitude", text: $model.address.latitude)
                .keyboardType(.numbersAndPunctuation)
                .accessibilityIdentifier("verification.address.latitude")
            Text("verification.latitudeHelp").font(.footnote)
            PostTextField(title: "verification.longitude", text: $model.address.longitude)
                .keyboardType(.numbersAndPunctuation)
                .accessibilityIdentifier("verification.address.longitude")
            Text("verification.longitudeHelp").font(.footnote)
        }
        // The keyboard does not learn or suggest what is typed here.
        .autocorrectionDisabled()
        Toggle("verification.confidential", isOn: $model.address.confidential)
            .accessibilityIdentifier("verification.address.confidential")
        Button("verification.addressSubmit") { Task { await model.requestAddress() } }
            .disabled(!model.canRequestAddress)
            .accessibilityIdentifier("verification.address.submit")
    }

    /// What became of each request. The address itself is not shown, because the app does not keep it.
    @ViewBuilder private func addresses(_ requests: [AddressRequest]) -> some View {
        Section("verification.addressRequests") {
            ForEach(requests) { item in
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: model.listingName(item.resourceUri, in: item.organizationId)).font(.headline)
                    Text(LocalizedStringKey(VerificationCopy.status(item.status)))
                    if item.status == "approved",
                       let until = item.approvalExpiresAt.flatMap(PublicTime.date) {
                        Text("verification.addressExpires \(Text(until, format: .dateTime.day().month().year()))")
                    }
                    if let reason = item.decisionReason, !reason.isEmpty {
                        Text("verification.reviewReason \(reason)")
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("verification.address.status")
            }
        }
    }
}
