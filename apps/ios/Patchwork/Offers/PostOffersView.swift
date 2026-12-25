import SwiftUI

/// One post: how to answer it, or for its owner, the answers, places and suggested helpers.
struct PostOffersView: View {
    private let member: Member
    @State private var model: OffersModel

    init(member: Member, uri: String) {
        self.member = member
        _model = State(initialValue: OffersModel(api: OffersAPI(api: member.api, did: member.did), uri: uri))
    }

    var body: some View {
        OffersScreen(model: model) {
            if let post = model.post {
                Section {
                    Text(verbatim: post.title).font(.title2).accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("offers.post")
                    Text(LocalizedStringKey(DiscoveryCopy.status(post.status)))
                    if let summary = post.summary, !summary.isEmpty { Text(verbatim: summary) }
                }
            }
            if model.gone { Section { Text("offers.gone").accessibilityIdentifier("offers.gone") } }
            if let mine = model.mine, let uri = model.uri {
                if model.owner {
                    OwnerSections(model: model, mine: mine, uri: uri)
                } else {
                    ResponderSections(member: member, model: model, mine: mine, uri: uri)
                }
            }
        }
        .screenTitle("offers.title")
    }
}

/// What happens after an acceptance: the inbox leads to the messages and the meeting time.
private struct NextStep: View {
    let agreement: Agreement

    var body: some View {
        Text("offers.connected \(shortDID(agreement.counterpartDid))").accessibilityIdentifier("offers.connected")
        if agreement.status == "active" { Text("offers.nextStep").accessibilityIdentifier("offers.next") }
    }
}

private struct SectionTitle: View {
    let title: LocalizedStringKey

    var body: some View {
        Text(title).font(.headline).accessibilityAddTraits(.isHeader)
    }
}

private struct ResponderSections: View {
    let member: Member
    let model: OffersModel
    let mine: Coordination
    let uri: String

    var body: some View {
        let answers = mine.offers.filter { $0.requestUri == uri && !$0.received }
        let standing = mine.standing(uri)
        ForEach(standing.map { [$0] } ?? Array(answers.prefix(1))) { offer in
            Section {
                SectionTitle(title: "offers.yourAnswer")
                OfferText(offer: offer, mine: mine)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("offers.answer")
                if offer.pending {
                    let title: LocalizedStringKey = offer.ask ? "offers.withdrawAsk" : "offers.withdraw"
                    Button(title, role: .destructive) { Task { await model.decide(offer, .cancel) } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("offers.withdraw")
                }
                if let agreement = mine.agreement(offer) { NextStep(agreement: agreement) }
            }
        }
        if let post = model.post, standing == nil {
            if let closed = post.closed {
                Section {
                    Text(OffersCopy.closed(closed, offer: post.isOffer)).accessibilityIdentifier("offers.closed")
                }
            } else {
                form(post)
            }
        }
        RecordSafety(uri: uri)
    }

    private func form(_ post: AidPost) -> some View {
        let ask = post.isOffer
        let how: LocalizedStringKey = ask ? "offers.howAsk" : "offers.howOffer"
        let privacy: LocalizedStringKey = ask ? "offers.askPrivacy" : "offers.privacy"
        let label: LocalizedStringKey = ask ? "offers.askNote" : "offers.note"
        let sequence: LocalizedStringKey = ask ? "offers.askSequence" : "offers.sequence"
        let send: LocalizedStringKey = ask ? "offers.ask" : "offers.offer"
        return Section {
            SectionTitle(title: how)
            if post.status == "in-progress" { Text("offers.inProgress").accessibilityIdentifier("offers.inProgress") }
            Text(privacy)
            VStack(alignment: .leading) {
                Text(label).font(.subheadline).foregroundStyle(.secondary).accessibilityHidden(true)
                TextField(label, text: Binding { model.note } set: { model.edit(note: $0) },
                          prompt: Text(verbatim: ""), axis: .vertical)
                    .lineLimit(3...10)
                    .accessibilityIdentifier("offers.note")
            }
            .disabled(model.busy)
            Text(sequence)
            if model.needsProfile {
                NavigationLink("offers.openProfile") { VolunteerProfileView(member: member) }
                    .accessibilityIdentifier("offers.profile")
            }
            Button(send) {
                closeKeyboard()
                Task { await model.respond() }
            }
            .disabled(model.busy)
            .accessibilityIdentifier("offers.respond")
        }
    }
}

private struct OwnerSections: View {
    let model: OffersModel
    let mine: Coordination
    let uri: String

    var body: some View {
        let answers = mine.offers.filter { $0.requestUri == uri && $0.received }
        let pickup = mine.pickup(uri)
        Section {
            SectionTitle(title: "offers.received")
            if pickup?.configured != true {
                let explained: LocalizedStringKey = model.post?.isOffer == true ? "offers.ownerOffer" : "offers.ownerRequest"
                Text(explained)
            }
            if pickup?.full == true { Text("offers.full").accessibilityIdentifier("offers.full") }
            if answers.isEmpty { Text("offers.receivedNone").accessibilityIdentifier("offers.received.none") }
            if answers.contains(where: \.pending) { Text("offers.identity") }
        }
        // The ones waiting for an answer come first.
        ForEach(answers.filter(\.pending) + answers.filter { !$0.pending }) { offer in
            ReceivedOffer(model: model, mine: mine, offer: offer, room: pickup?.full != true)
        }
        if let pickup, !pickup.finished {
            PickupPlaces(model: model, pickup: pickup)
            if ["open", "triaged"].contains(pickup.status) { SuggestedHelpers(model: model) }
        }
    }
}

private struct ReceivedOffer: View {
    let model: OffersModel
    let mine: Coordination
    let offer: Offer
    let room: Bool
    @State private var confirming = false

    var body: some View {
        Section {
            OfferText(offer: offer, mine: mine)
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("offers.received.\(offer.id)")
            if offer.pending {
                Button("offers.accept") { confirming = true }
                    .disabled(model.busy || !room)
                    .accessibilityIdentifier("offers.accept.\(offer.id)")
                    .alert("offers.acceptQuestion", isPresented: $confirming) {
                        Button("offers.accept") { Task { await model.decide(offer, .accept) } }
                        Button("offers.goBack", role: .cancel) {}
                    } message: {
                        Text("offers.acceptExplained")
                    }
                Button("offers.decline", role: .destructive) { Task { await model.decide(offer, .decline) } }
                    .disabled(model.busy)
                    .accessibilityIdentifier("offers.decline.\(offer.id)")
            }
            if let agreement = mine.agreement(offer) { NextStep(agreement: agreement) }
        }
    }
}

private struct PickupPlaces: View {
    let model: OffersModel
    let pickup: Pickup
    @State private var chosen = 1
    @State private var confirming = false

    var body: some View {
        Section {
            SectionTitle(title: "offers.pickup")
            Text("offers.places \(pickup.occupied) \(pickup.helperCapacity) \(pickup.active)")
                .onChange(of: pickup, initial: true) {
                    chosen = min(max(pickup.helperCapacity, pickup.places.lowerBound), pickup.places.upperBound)
                }
                .accessibilityIdentifier("offers.places")
            if !pickup.open {
                Text("offers.pickupUnknown").accessibilityIdentifier("offers.pickup.unknown")
            } else {
                Text("offers.pickupPolicy").font(.footnote)
                Stepper("offers.capacity \(chosen)", value: $chosen, in: pickup.places)
                    .disabled(model.busy)
                    .accessibilityIdentifier("offers.capacity")
                Button("offers.capacitySave") { Task { await model.setCapacity(chosen) } }
                    .disabled(model.busy || pickup.configured && chosen == pickup.helperCapacity)
                    .accessibilityIdentifier("offers.capacity.save")
                if pickup.configured { close }
            }
        }
    }

    @ViewBuilder private var close: some View {
        Button("offers.pickupClose", role: .destructive) { confirming = true }
            .disabled(model.busy || !pickup.canClose)
            .accessibilityIdentifier("offers.pickup.close")
            .alert("offers.pickupQuestion", isPresented: $confirming) {
                Button("offers.pickupClose", role: .destructive) { Task { await model.closePickup() } }
                Button("offers.goBack", role: .cancel) {}
            } message: {
                Text("offers.pickupExplained")
            }
        if pickup.active > 0 { Text("offers.refusedActive").font(.footnote) }
    }
}

/// Suggestions with the server's reasons. There is no way to ask one of them yet.
private struct SuggestedHelpers: View {
    @Bindable var model: OffersModel
    @Environment(\.locale) private var locale

    var body: some View {
        Section {
            SectionTitle(title: "offers.suggested")
            Text("offers.suggestedHelp").accessibilityIdentifier("offers.suggested.help")
            field("offers.languages", "offers.languagesExample", $model.languages, identifier: "offers.languages")
            field("offers.needs", "offers.needsExample", $model.needs, identifier: "offers.needs")
            Button("offers.suggest") { Task { await model.suggest() } }
                .disabled(model.busy)
                .accessibilityIdentifier("offers.suggest")
        }
        if let suggestions = model.suggestions { found(suggestions) }
    }

    private func field(_ title: LocalizedStringKey, _ hint: LocalizedStringKey, _ text: Binding<String>,
                       identifier: String) -> some View {
        VStack(alignment: .leading) {
            Text(title).font(.subheadline).foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(title, text: text, prompt: Text(verbatim: ""))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityHint(Text(hint))
                .accessibilityIdentifier(identifier)
            Text(hint).font(.footnote).foregroundStyle(.secondary).accessibilityHidden(true)
        }
        .disabled(model.busy)
    }

    @ViewBuilder private func found(_ suggestions: [Suggestion]) -> some View {
        Section {
            if suggestions.isEmpty {
                Text("offers.suggestedNone").accessibilityIdentifier("offers.suggested.none")
            } else {
                Text("offers.suggestedCount \(suggestions.count)").accessibilityIdentifier("offers.suggested.count")
                if suggestions.contains(where: { !$0.isResource }) {
                    Text("offers.cannotAsk").accessibilityIdentifier("offers.cannotAsk")
                }
            }
        }
        ForEach(Array(suggestions.enumerated()), id: \.offset) { index, suggestion in
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    name(suggestion, number: index + 1).font(.headline)
                    ForEach(Array(suggestion.reasons.enumerated()), id: \.offset) { _, reason in
                        OffersCopy.reason(reason, locale)
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("offers.suggestion")
                if suggestion.isResource {
                    NavigationLink("offers.openListing") {
                        ResourceListingView(uri: suggestion.ref, dataset: .all, repository: DiscoveryRepository(
                            baseURL: AppConfiguration.current.apiBaseURL,
                            geographyDirectory: Bundle.main.resourceURL ?? Bundle.main.bundleURL))
                    }
                    .accessibilityLabel(Text("offers.openListing") + Text(verbatim: ": " + suggestion.label))
                    .accessibilityIdentifier("offers.listing")
                }
            }
        }
    }

    /// A volunteer has no name here. A listing's name is public.
    private func name(_ suggestion: Suggestion, number: Int) -> Text {
        if suggestion.isResource { return Text(verbatim: suggestion.label) }
        return suggestion.kind == "volunteer" ? Text("offers.volunteer \(number)") : Text("offers.suggestionOther \(number)")
    }
}
