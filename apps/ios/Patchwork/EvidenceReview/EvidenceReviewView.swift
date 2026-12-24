import SwiftUI

/// What waits for a reviewer of verification: applications, appeals and requests to show an exact address.
/// An address is not in these lists. Reached from "Moderation".
struct EvidenceReviewView: View {
    @State private var model: EvidenceReviewModel
    @Environment(NativeAuth.self) private var auth
    @Environment(\.locale) private var locale

    init(queue: ModerationModel, me: String) {
        _model = State(initialValue: EvidenceReviewModel(api: EvidenceReviewAPI(api: queue.api.api), gate: queue.gate,
                                                         me: me) { [weak queue] in queue?.deny() })
    }

    var body: some View {
        let moderates = auth.state.identity?.moderates == true
        List {
            if model.denied || !moderates {
                Text("moderation.denied").accessibilityIdentifier("moderation.denied")
            } else {
                Section {
                    Text("evidence.intro")
                    if model.loading { ProgressView { Text("moderation.loading") } }
                    if let failure = model.failure {
                        Text(LocalizedStringKey(failure.reviewWords)).accessibilityIdentifier("evidence.failure")
                        if model.queue != nil { Text("evidence.listsOld") }
                    }
                    Button("evidence.refresh") { Task { await model.load() } }
                        .disabled(model.loading)
                        .accessibilityIdentifier("evidence.refresh")
                }
                if let queue = model.queue { lists(queue) }
            }
        }
        .navigationTitle(Text("evidence.title"))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $model.page) { EvidenceCaseView($0, lists: model) }
        .coveredInAppSwitcher(typed: false)
        .task { if model.queue == nil { await model.load() } }
        .onChange(of: model.page) { _, page in
            // What was decided there belongs in the lists.
            if page == nil { Task { await model.load() } }
        }
        .onChange(of: model.failure?.code) { announce(model.failure?.reviewWords, locale) }
        .onChange(of: moderates) { _, moderates in if !moderates { model.deny() } }
        .onChange(of: model.denied) { _, denied in
            if denied { Task { await auth.recheck() } }
        }
    }

    @ViewBuilder private func lists(_ queue: EvidenceQueue) -> some View {
        Section {
            if queue.applications.isEmpty { Text("evidence.noApplications") }
            ForEach(Array(queue.applications.enumerated()), id: \.element.id) { index, item in
                row(.application(item.id), "evidence.application.\(index)") { ApplicationFacts(item: item) }
            }
        } header: {
            Text("evidence.applications")
        } footer: {
            Text("evidence.applicationsHelp")
        }
        Section("evidence.appeals") {
            if queue.appeals.isEmpty { Text("evidence.noAppeals") }
            ForEach(Array(queue.appeals.enumerated()), id: \.element.id) { index, item in
                row(.appeal(item.id), "evidence.appeal.\(index)") { AppealFacts(item: item) }
            }
        }
        Section {
            if queue.addresses.isEmpty { Text("evidence.noAddresses") }
            ForEach(Array(queue.addresses.enumerated()), id: \.element.id) { index, item in
                row(.address(item.id), "evidence.address.\(index)") { AddressFacts(item: item) }
            }
        } header: {
            Text("evidence.addresses")
        } footer: {
            Text("evidence.addressesHelp")
        }
    }

    private func row<Facts: View>(_ ref: EvidenceRef, _ identifier: String,
                                  @ViewBuilder facts: () -> Facts) -> some View {
        let shown = facts()
        return Button { model.page = ref } label: {
            VStack(alignment: .leading, spacing: 8) { shown }.frame(maxWidth: .infinity, alignment: .leading)
        }
        .foregroundStyle(Color.primary)
        .accessibilityIdentifier(identifier)
    }
}

/// One row of a list, and the top of the open case.
struct ApplicationFacts: View {
    let item: ReviewApplication

    var body: some View {
        Text(LocalizedStringKey(VerificationCopy.subject(item.subject))).font(.headline)
        Fact("evidence.status", words: VerificationCopy.status(item.status))
        Fact("evidence.applicant", verbatim: item.applicantDid)
        TimeFact(name: "evidence.sent", time: item.submittedAt)
        if item.status == "approved", let expires = item.expiresAt { TimeFact(name: "evidence.expires", time: expires) }
    }
}

struct AppealFacts: View {
    let item: ReviewAppeal

    var body: some View {
        Text("evidence.appeal").font(.headline)
        Fact("evidence.status", words: VerificationCopy.status(item.status))
        Fact("evidence.applicant", verbatim: item.applicantDid)
        TimeFact(name: "evidence.sent", time: item.submittedAt)
    }
}

struct AddressFacts: View {
    let item: ReviewAddress

    var body: some View {
        Text("evidence.address").font(.headline)
        Fact("evidence.status", words: VerificationCopy.status(item.status))
        Fact("evidence.applicant", verbatim: item.applicantDid)
        Fact("evidence.listing", verbatim: item.resourceUri)
        TimeFact(name: "evidence.sent", time: item.requestedAt)
        if item.confidentialFacility { Text("evidence.confidentialMark").bold() }
    }
}
