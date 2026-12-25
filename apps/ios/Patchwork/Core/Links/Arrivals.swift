import Foundation
import Observation

/// What a link or a tapped notification asks for.
struct Arrival: Hashable {
    enum What: Hashable {
        case link(LinkTarget)
        /// The ID of a notification. It names no screen: that comes from the member's own list.
        case notification(String)
    }

    let what: What
    /// Whose arrival this is, when the phone knows.
    let did: String?

    /// What anyone may see opens without a sign-in.
    var publicTarget: LinkTarget? {
        switch what {
        case .link(let target):
            switch target {
            case .listing, .request: return target
            default: return nil
            }
        case .notification: return nil
        }
    }

    /// Whether `member` may be led there. A notification always may: its list says when it was another account's.
    func isFor(_ member: String) -> Bool {
        if case .notification = what { return true }
        return publicTarget != nil || did == nil || did == member
    }
}

/// Keeps the last arrival until the app's screens take it, also while the app is still starting.
@MainActor @Observable
final class Arrivals {
    private(set) var next: Arrival?
    /// The person agreed to leave what is open for it.
    @ObservationIgnored private(set) var agreed = false

    /// The app was opened with `url`. Returns the page to hand to the browser when it is no screen of the app.
    func opened(_ url: URL, on origin: URL, member: String?) -> URL? {
        guard let path = AppLinks.path(of: url, on: origin) else {
            // iOS sends only addresses of the app's own website here. Anything else is left alone.
            return url.host()?.lowercased() == origin.host()?.lowercased() ? url : nil
        }
        guard let target = AppLinks.publicTarget(path) else { return url }
        next = Arrival(what: .link(target), did: member)
        return nil
    }

    /// The person tapped a notification. Only its ID is used. `owner` turned notifications on, when that is known.
    func tapped(_ message: [AnyHashable: Any], owner: String?) {
        guard let id = message["notificationId"] as? String, AppLinks.isID(id) else { return }
        next = Arrival(what: .notification(id.lowercased()), did: owner)
    }

    func agree() { agreed = true }

    func take() -> Arrival? {
        defer { (next, agreed) = (nil, false) }
        return next
    }
}
