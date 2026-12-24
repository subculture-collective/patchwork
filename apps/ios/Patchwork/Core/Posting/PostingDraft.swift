import Foundation

enum PostKind: String, Codable, CaseIterable {
    case request, offer
}

enum AidCategory: String, Codable, CaseIterable {
    case food, shelter, medical, transport, childcare, other
}

enum PostingIssue: Equatable {
    case title, details, location, unsupportedZIP, timeOrder
}

/// What the person has typed, with the fields and limits of the web form's draft in
/// `apps/web/src/features/posting-draft.ts`. Only these fields are ever saved. There is no place for a
/// position or an attachment. Never print or log it.
struct PostingDraft: Codable, Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    static let titleLimit = 140
    static let detailsLimit = 5000
    static let postalCodeLimit = 5
    static let tagsLimit = 1000

    var kind = PostKind.request
    var title = ""
    var details = ""
    var postalCode = ""
    /// Show the county instead of a ZIP that covers little land.
    var countyInstead = false
    var category = AidCategory.food
    var urgency = 4
    var tagsText = ""
    /// Local times as `LocalTime` writes them, or empty.
    var startAt = ""
    var endAt = ""

    var description: String { "PostingDraft(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

extension PostingDraft {
    /// Cut to the limits, which count UTF-16 units as the web form does.
    var limited: PostingDraft {
        var draft = self
        draft.title = title.limited(to: Self.titleLimit)
        draft.details = details.limited(to: Self.detailsLimit)
        draft.postalCode = postalCode.limited(to: Self.postalCodeLimit)
        draft.tagsText = tagsText.limited(to: Self.tagsLimit)
        return draft
    }

    /// False for anything this app would not have saved.
    var isValid: Bool {
        self == limited && (1...5).contains(urgency)
            && [startAt, endAt].allSatisfy { $0.isEmpty || LocalTime.components($0) != nil }
    }

    /// Repeats the rules of `validatePostingDraft` in `apps/web/src/posting-form.ts`. `area` is the ZIP's.
    func issues(area: PostalArea?, zone: TimeZone) -> [PostingIssue] {
        var issues: [PostingIssue] = []
        if title.webTrimmed.isEmpty { issues.append(.title) }
        if details.webTrimmed.isEmpty { issues.append(.details) }
        if area == nil { issues.append(postalCode.utf16.count == Self.postalCodeLimit ? .unsupportedZIP : .location) }
        // Like the web, a time window counts only when both ends are set.
        if let start = LocalTime.date(startAt, in: zone), let end = LocalTime.date(endAt, in: zone), start >= end {
            issues.append(.timeOrder)
        }
        return issues
    }

    /// What publishing would send, or nil while something the post needs is missing. `area` is the ZIP's.
    func post(in area: PostalArea?) -> NormalizedPost? {
        let title = title.webTrimmed, details = details.webTrimmed
        guard let area, !title.isEmpty, !details.isEmpty else { return nil }
        // An offer has no urgency of its own.
        let level = kind == .offer ? "low" : urgency >= 5 ? "critical" : urgency == 4 ? "high"
            : urgency == 3 ? "medium" : "low"
        return NormalizedPost(kind: kind, title: title, details: details, category: category, urgency: level,
                              postalCode: countyInstead && area.isSmall ? nil : postalCode, countyId: area.countyId)
    }

    /// A request about a directory listing, filled in as the web's "Ask the community for help" link
    /// does. The ZIP is the one that was searched for. The composer drops a ZIP it has no area for.
    static func asking(title: String, category: String, searchedZip: String) -> PostingDraft {
        var draft = PostingDraft(title: title)
        // The aid category the kind of listing is mostly about. The person can change it.
        draft.category = switch category {
        case "food-bank": .food
        case "shelter": .shelter
        case "clinic": .medical
        default: .other
        }
        if searchedZip.wholeMatch(of: #/[0-9]{5}/#) != nil { draft.postalCode = searchedZip }
        return draft.limited
    }
}

/// A time without a zone, such as `2026-12-24T09:00`, as the web form keeps it.
enum LocalTime {
    static func components(_ text: String) -> DateComponents? {
        guard let match = text.wholeMatch(of: #/([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2})/#) else { return nil }
        let parts = DateComponents(year: Int(match.1), month: Int(match.2), day: Int(match.3),
                                   hour: Int(match.4), minute: Int(match.5))
        return parts.isValidDate(in: calendar(.gmt)) ? parts : nil
    }

    static func date(_ text: String, in zone: TimeZone) -> Date? {
        components(text).flatMap { calendar(zone).date(from: $0) }
    }

    static func text(_ date: Date, in zone: TimeZone) -> String {
        let parts = calendar(zone).dateComponents([.year, .month, .day, .hour, .minute], from: date)
        return String(format: "%04d-%02d-%02dT%02d:%02d", parts.year ?? 0, parts.month ?? 0, parts.day ?? 0,
                      parts.hour ?? 0, parts.minute ?? 0)
    }

    /// The phone may use another calendar.
    private static func calendar(_ zone: TimeZone) -> Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar
    }
}

extension String {
    /// Cut to the server's limit, which counts UTF-16 units. Never splits a character in two.
    func limited(to limit: Int) -> String {
        guard utf16.count > limit else { return self }
        var used = 0
        return String(prefix { character in
            used += character.utf16.count
            return used <= limit
        })
    }
}

extension String {
    /// Without what JavaScript's `trim` removes at both ends, so that both forms agree on what is sent.
    var webTrimmed: String {
        func isSpace(_ scalar: Unicode.Scalar) -> Bool {
            switch scalar.properties.generalCategory {
            case .spaceSeparator, .lineSeparator, .paragraphSeparator: true
            default: (0x09...0x0D).contains(scalar.value) || scalar.value == 0xFEFF
            }
        }
        let scalars = unicodeScalars
        guard let first = scalars.firstIndex(where: { !isSpace($0) }),
              let last = scalars.lastIndex(where: { !isSpace($0) }) else { return "" }
        return String(String.UnicodeScalarView(scalars[first...last]))
    }
}
