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
        if title.isBlank { issues.append(.title) }
        if details.isBlank { issues.append(.details) }
        if area == nil { issues.append(postalCode.utf16.count == Self.postalCodeLimit ? .unsupportedZIP : .location) }
        // Like the web, a time window counts only when both ends are set.
        if let start = LocalTime.date(startAt, in: zone), let end = LocalTime.date(endAt, in: zone), start >= end {
            issues.append(.timeOrder)
        }
        return issues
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

private extension String {
    /// Never splits a character in two.
    func limited(to limit: Int) -> String {
        guard utf16.count > limit else { return self }
        var used = 0
        return String(prefix { character in
            used += character.utf16.count
            return used <= limit
        })
    }

    /// Holds only what JavaScript's `trim` removes, so that both forms agree on what is empty.
    var isBlank: Bool {
        unicodeScalars.allSatisfy { scalar in
            switch scalar.properties.generalCategory {
            case .spaceSeparator, .lineSeparator, .paragraphSeparator: true
            default: (0x09...0x0D).contains(scalar.value) || scalar.value == 0xFEFF
            }
        }
    }
}
