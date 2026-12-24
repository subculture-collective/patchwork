import Foundation

/// Every screen a link or a notification can open. Nothing else in the app turns a path into a screen.
enum LinkTarget: Hashable {
    /// A public listing, by its address in the directory.
    case listing(String)
    /// A public request or offer.
    case request(String)
    case group(String)
    /// The inbox, or one connection in it.
    case inbox(String?)
    case scheduling(String)
    case chat(String)
    case groups, verification, organizations, moderation, notifications
    /// On the website these notifications lead to giving, which the app does not have.
    case settings
}

enum AppLinks {
    /// What a link from outside the app opens: a screen that anyone may see, or nothing.
    static func publicTarget(_ path: String) -> LinkTarget? {
        guard let address = Address(path) else { return nil }
        switch address.path {
        case "/requests/view":
            guard let uri = address.value("uri"), uri.wholeMatch(of: aidPost) != nil else { return nil }
            return .request(uri)
        case "/groups":
            return address.id("group").map { .group($0) }
        default:
            guard let id = address.path.wholeMatch(of: #/\/places\/([a-z0-9][a-z0-9-]{0,99})/#)?.1 else { return nil }
            return .listing(ResourceListing.catalog + id)
        }
    }

    /// What the path in one of the member's own notifications opens. Nil when this version does not know it.
    static func notificationTarget(_ path: String) -> LinkTarget? {
        guard let address = Address(path) else { return nil }
        switch address.path {
        case "/inbox":
            guard address.has("connection") else { return .inbox(nil) }
            return address.id("connection").map { .inbox($0) }
        case "/activity": return .inbox(nil)
        case "/scheduling": return address.id("connection").map { .scheduling($0) }
        case "/chat": return address.id("conversation").map { .chat($0) }
        case "/groups" where !address.has("group"): return .groups
        case "/verification": return .verification
        case "/organizations": return .organizations
        case "/moderation": return .moderation
        case "/settings": return .settings
        case "/notifications": return .notifications
        default: return publicTarget(path)
        }
    }

    /// The path and query of `url` when it is on `origin` exactly: same scheme, host and port, and no sign-in part.
    static func path(of url: URL, on origin: URL) -> String? {
        guard let parts = URLComponents(url: url, resolvingAgainstBaseURL: true),
              let own = URLComponents(url: origin, resolvingAgainstBaseURL: true),
              parts.user == nil, parts.password == nil, own.host != nil,
              parts.scheme?.lowercased() == own.scheme?.lowercased(),
              parts.host?.lowercased() == own.host?.lowercased(), port(parts) == port(own) else { return nil }
        let path = parts.percentEncodedPath.isEmpty ? "/" : parts.percentEncodedPath
        return path + (parts.percentEncodedQuery.map { "?" + $0 } ?? "")
    }

    /// The page of the website at `path`, or nil when that would lead anywhere else.
    static func page(_ path: String, on origin: URL) -> URL? {
        guard Address(path) != nil, var parts = URLComponents(url: origin, resolvingAgainstBaseURL: true) else { return nil }
        parts.path = ""
        guard let base = parts.string, let url = URL(string: base + path), self.path(of: url, on: origin) != nil else {
            return nil
        }
        return url
    }

    static func isID(_ value: String) -> Bool {
        value.wholeMatch(of: #/[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}/#) != nil
    }

    private static func port(_ parts: URLComponents) -> Int {
        parts.port ?? (parts.scheme?.lowercased() == "https" ? 443 : 80)
    }

    private static var aidPost: Regex<Substring> {
        #/at:\/\/did:[a-z]+:[A-Za-z0-9._:%-]+\/app\.patchwork\.aid\.post\/[A-Za-z0-9._:~-]+/#
    }
}

/// One path with its query, read strictly: anything unclear is no address.
private struct Address {
    let path: String
    private var values: [String: [String]] = [:]

    init?(_ text: String) {
        // Only what a web address may contain, so nothing here can be read in two ways.
        guard text.utf8.count <= 2000, text.hasPrefix("/"), !text.hasPrefix("//"),
              text.wholeMatch(of: #/[A-Za-z0-9\-._~:\/?#\[\]@!$&'()*+,;=%]+/#) != nil else { return nil }
        let page = text.prefix { $0 != "#" }
        let parts = page.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        path = String(parts[0])
        guard parts.count == 2 else { return }
        for pair in parts[1].split(separator: "&") {
            let sides = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard let name = sides[0].removingPercentEncoding,
                  let value = (sides.count == 2 ? sides[1] : "").removingPercentEncoding else { return nil }
            values[name, default: []].append(value)
        }
    }

    func has(_ name: String) -> Bool { values[name] != nil }

    /// The value of a name that is there exactly once.
    func value(_ name: String) -> String? { values[name]?.count == 1 ? values[name]?.first : nil }

    func id(_ name: String) -> String? {
        value(name).flatMap { AppLinks.isID($0) ? $0.lowercased() : nil }
    }
}
