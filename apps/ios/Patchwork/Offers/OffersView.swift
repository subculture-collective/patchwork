import SwiftUI

/// The member's posts that can be answered or have places, and their answers to other people.
struct OffersView: View {
    private let member: Member
    @State private var model: OffersModel

    init(member: Member) {
        self.member = member
        _model = State(initialValue: OffersModel(api: OffersAPI(api: member.api, did: member.did)))
    }

    var body: some View {
        OffersScreen(model: model) {
            if let mine = model.mine {
                own(mine)
                sent(mine)
            }
        }
        .navigationTitle(Text("offers.title"))
    }

    private func own(_ mine: Coordination) -> some View {
        Section {
            if mine.ownPosts.isEmpty { Text("offers.ownNone").accessibilityIdentifier("offers.own.none") }
            ForEach(mine.ownPosts, id: \.self) { uri in
                let answers = mine.offers.filter { $0.received && $0.requestUri == uri }
                let waiting = answers.filter(\.pending).count
                NavigationLink {
                    PostOffersView(member: member, uri: uri)
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        if let title = model.titles[uri] {
                            Text(verbatim: title).font(.headline)
                        } else {
                            let name: LocalizedStringKey = answers.contains(where: \.ask)
                                ? "offers.yourOffer" : "offers.yourRequest"
                            Text(name).font(.headline)
                        }
                        if waiting == 0 { Text("offers.waitingNone") } else { Text("offers.waiting \(waiting)") }
                        if let pickup = mine.pickup(uri), pickup.configured {
                            Text("offers.places \(pickup.occupied) \(pickup.helperCapacity) \(pickup.active)")
                        }
                    }
                }
                .accessibilityIdentifier("offers.own")
            }
        } header: {
            Text("offers.ownPosts")
        }
    }

    private func sent(_ mine: Coordination) -> some View {
        let offers = mine.offers.filter { !$0.received }
        return Section {
            if offers.isEmpty { Text("offers.sentNone").accessibilityIdentifier("offers.sent.none") }
            ForEach(offers) { offer in
                NavigationLink {
                    PostOffersView(member: member, uri: offer.requestUri)
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        let name: LocalizedStringKey = offer.ask ? "offers.sentAsk" : "offers.sentOffer"
                        Text(name).font(.headline)
                        OfferText(offer: offer, mine: mine)
                    }
                }
                .accessibilityIdentifier("offers.sent")
            }
        } header: {
            Text("offers.sentHeading")
        }
    }
}
