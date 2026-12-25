import Foundation

// The form's copy of packages/shared/src/resource-profile.ts. Each part remembers what was published, and only a
// part the steward changed is written again, so whatever the form does not show is sent back as it was.

extension PublishedValue: Encodable {
    func encode(to encoder: Encoder) throws {
        var value = encoder.singleValueContainer()
        switch self {
        case .null: try value.encodeNil()
        case .bool(let bool): try value.encode(bool)
        case .number(let number):
            if let whole = Int(exactly: number) { try value.encode(whole) } else { try value.encode(number) }
        case .text(let text): try value.encode(text)
        case .list(let list): try value.encode(list)
        case .object(let object): try value.encode(object)
        }
    }

    /// The value without these keys, however deep.
    func without(_ keys: Set<String>) -> PublishedValue {
        switch self {
        case .list(let list): .list(list.map { $0.without(keys) })
        case .object(let object):
            .object(object.filter { !keys.contains($0.key) }.mapValues { $0.without(keys) })
        default: self
        }
    }

    /// What was said, leaving out when it was confirmed.
    var said: PublishedValue { without(["confirmedAt", "expiresAt", "reviewStatus"]) }
}

/// A part of a service with one value, in the order of the web form.
enum ServicePart: String, CaseIterable, Identifiable {
    case serviceArea, eligibilityNotes, cost, languages, accessibility, documents, delivery, appointment
    case application = "applicationUrl"

    enum Kind { case text, list, choice, link }

    var id: String { rawValue }

    var kind: Kind {
        switch self {
        case .serviceArea, .eligibilityNotes, .cost: .text
        case .languages, .accessibility, .documents: .list
        case .delivery, .appointment: .choice
        case .application: .link
        }
    }

    /// In characters, for a list on each line.
    var limit: Int {
        switch self {
        case .serviceArea, .eligibilityNotes: 1000
        case .cost: 500
        case .languages: 80
        case .accessibility: 160
        case .documents: 200
        case .delivery, .appointment, .application: 0
        }
    }

    var choices: [String] {
        switch self {
        case .delivery: ["in-person", "remote", "hybrid"]
        case .appointment: ["required", "recommended", "walk-in"]
        default: []
        }
    }
}

/// The server's limits on how many entries there are.
enum ServiceLimit {
    static let services = 50, weekly = 28, dates = 100, intervals = 8, rules = 30, lines = 30
    static let name = 160, organization = 200, description = 500
}

/// Times as typed, on a 24-hour clock where the service is. They are never moved to the phone's time zone.
struct IntervalDraft: Equatable, Identifiable {
    let id: Int
    var start = ""
    var end = ""
}

/// `day` counts from Sunday, which is 0.
struct WeeklyDraft: Equatable, Identifiable {
    let id: Int
    var day = 1
    var start = "09:00"
    var end = "17:00"
}

/// A date with no intervals is a closure.
struct DateDraft: Equatable, Identifiable {
    let id: Int
    var date = ""
    var intervals: [IntervalDraft] = []
}

struct HoursDraft: Equatable {
    var zone = ""
    var weekly: [WeeklyDraft] = []
    var dates: [DateDraft] = []
}

struct RuleDraft: Equatable {
    var question = ServiceQuestion.ageYears
    var comparison = RuleOperator.atLeast
    var value = "18"
    var description = ""

    /// A new question starts over, as on the web.
    mutating func ask(_ next: ServiceQuestion) {
        guard next != question else { return }
        question = next
        comparison = .equals
        value = switch next.kind {
        case .number: "0"
        case .state: ""
        case .yesNo: "false"
        }
    }

    func answer(decimalSeparator: String) -> RuleAnswer? {
        let typed = ListingField.trimmed(value)
        return question.answer(typed, decimalSeparator: decimalSeparator) ?? question.answer(typed)
    }
}

/// `draft` is nil for a rule this app cannot read, and `raw` is nil for one added here.
struct RuleEntry: Equatable, Identifiable {
    let id: Int
    var draft: RuleDraft?
    var raw: PublishedValue?
}

/// Who a changed detail is said to come from, and the time it is stamped with until the server sets its own.
struct ServiceSource {
    let url, name: String
    let stamp: Date

    var evidence: PublishedValue {
        let style = Date.ISO8601FormatStyle()
        return .object([
            "sourceUrl": .text(url), "sourceName": .text(name), "confirmedAt": .text(stamp.formatted(style)),
            "expiresAt": .text(stamp.addingTimeInterval(30 * 86_400).formatted(style)),
            "reviewStatus": .text("reviewed")])
    }
}

/// Something the server would refuse.
enum ServiceIssue: Equatable {
    case missing, notALink, badTime, sameTime, backwards, badDate, sameDate, badZone, badNumber, badState
    case tooLong(Int), tooManyLines(Int), lineTooLong(Int)
}

/// The server answers bad input without saying where, so this says it. `service` is nil for the organization name.
/// `field` is `name`, a part, `zone`, `weekly.0.start`, `date.0.date`, `date.0.1.end` or `rule.0.value`.
struct ServiceProblem: Equatable, Identifiable {
    let service: String?
    let field: String
    let issue: ServiceIssue
    var id: String { "\(service ?? "")/\(field)" }
}

struct ServiceDraft: Equatable, Identifiable {
    let id: String
    /// What this came from, or nil for a service added here.
    var raw: PublishedValue?
    var name = ""
    var values: [ServicePart: String] = [:]
    var hours: HoursDraft?
    var rules: [RuleEntry] = []
    /// Parts this app cannot read. They are not offered for editing.
    var locked: Set<ServicePart> = []
    var hoursLocked = false
    var rulesLocked = false
    /// Some of the service cannot be shown, so the steward cannot say they checked all of it.
    var partlyUnread = false
    /// An entry that is not a service this app understands. It is kept whole.
    var opaque = false
    var reconfirm = false

    var isNew: Bool { raw == nil }

    static func new() -> ServiceDraft { ServiceDraft(id: UUID().uuidString.lowercased()) }

    init(id: String) { self.id = id }

    init(published value: PublishedValue, at index: Int) {
        guard let json = value.object, let id = json["id"]?.text, let name = json["name"]?.text else {
            self.id = "#\(index)"
            raw = value
            name = value.object?["name"]?.text ?? ""
            partlyUnread = true
            opaque = true
            return
        }
        self.id = id
        raw = value
        self.name = name
        let decoded = Self.read(json)
        // A key beside the value and its evidence could qualify it, so such a part is left alone.
        func assertion(_ key: String) -> PublishedValue? {
            guard let part = json[key]?.object, part.keys.allSatisfy(["value", "evidence"].contains) else { return nil }
            return part["value"]
        }
        for part in ServicePart.allCases where json[part.rawValue] != nil && json[part.rawValue] != .null {
            let read = part == .application ? decoded.application?.values
                : ServiceFactKey(rawValue: part.rawValue).flatMap { decoded.facts[$0]?.values }
            guard let sent = assertion(part.rawValue), read != nil else {
                locked.insert(part)
                continue
            }
            values[part] = part.kind == .list ? sent.list?.compactMap(\.text).joined(separator: "\n") : sent.text
        }
        hours = assertion("hours").flatMap { Self.hours($0, decoded.hours?.value) }
        hoursLocked = hours == nil && json["hours"] != nil && json["hours"] != .null
        let rows = json["eligibility"]?.list ?? []
        rules = rows.enumerated().map { RuleEntry(id: $0.offset, draft: Self.rule($0.element), raw: $0.element) }
        rulesLocked = json["eligibility"] != nil && json["eligibility"] != .null && json["eligibility"]?.list == nil
        partlyUnread = decoded.incomplete || !locked.isEmpty || hoursLocked || rulesLocked
            || rules.contains { $0.draft == nil }
    }

    /// The service as the public screen reads it.
    private static func read(_ json: [String: PublishedValue]) -> ListedService {
        let profile = PublishedValue.object(["version": .number(1), "services": .list([.object(json)])])
        return ServiceProfile.read(own: profile, reviewed: nil)?.services.first ?? ListedService()
    }

    private static func rule(_ value: PublishedValue) -> RuleDraft? {
        let json = value.object ?? [:]
        guard let test = read(["eligibility": .list([value])]).rules.first?.test,
              let description = json["description"]?.text else { return nil }
        let typed = switch test.value {
        case .number(let number): Int(exactly: number).map(String.init) ?? String(number)
        case .text(let text): text
        case .yesNo(let yes): String(yes)
        }
        return RuleDraft(question: test.question, comparison: test.comparison, value: typed, description: description)
    }

    /// Nil for hours this app would change the meaning of by writing them back.
    private static func hours(_ value: PublishedValue, _ read: ServiceHours?) -> HoursDraft? {
        guard let read, read.zone != nil, let json = value.object,
              let dates = json["exceptions"]?.list, dates.count == read.exceptions.count else { return nil }
        func time(_ row: [String: PublishedValue], _ key: String) -> String {
            ServiceTime.clock(row[key]?.number.map(Int.init) ?? 0)
        }
        let weekly = (json["weekly"]?.list ?? []).compactMap(\.object).enumerated().map { index, row in
            WeeklyDraft(id: index, day: row["day"]?.number.map(Int.init) ?? 0, start: time(row, "start"),
                        end: time(row, "end"))
        }
        return HoursDraft(zone: read.zoneName, weekly: weekly,
            dates: dates.compactMap(\.object).enumerated().map { index, row in
                DateDraft(id: index, date: row["date"]?.text ?? "",
                          intervals: (row["intervals"]?.list ?? []).compactMap(\.object).enumerated().map { at, row in
                              IntervalDraft(id: at, start: time(row, "start"), end: time(row, "end"))
                          })
            })
    }

    private var published: ServiceDraft? { raw.map { ServiceDraft(published: $0, at: 0) } }

    fileprivate func json(_ source: ServiceSource, decimalSeparator: String) -> PublishedValue {
        if opaque, let raw { return raw }
        let was = published
        var json = raw?.object ?? ["id": .text(id), "eligibility": .list([])]
        func put(_ key: String, _ value: PublishedValue?) {
            json[key] = value.map { .object(["value": $0, "evidence": source.evidence]) }
        }
        if name != was?.name { json["name"] = .text(ListingField.trimmed(name)) }
        for part in ServicePart.allCases {
            let typed = values[part] ?? ""
            if locked.contains(part) || typed == (was?.values[part] ?? "") { continue }
            let text = ListingField.trimmed(typed)
            put(part.rawValue, text.isEmpty ? nil
                : part.kind == .list ? .list(Self.lines(typed).map(PublishedValue.text)) : .text(text))
        }
        if !hoursLocked && hours != was?.hours { put("hours", hours.map(Self.json)) }
        if !rulesLocked && (!rules.isEmpty || json["eligibility"] != nil) {
            json["eligibility"] = .list(rules.map { entry -> PublishedValue in
                // A rule that reads as published is sent as published, with whatever else it holds.
                if let raw = entry.raw, entry.draft == nil || entry.draft == Self.rule(raw) { return raw }
                let rule = entry.draft ?? RuleDraft()
                let answer: PublishedValue = switch rule.answer(decimalSeparator: decimalSeparator) {
                case .number(let number): .number(number)
                case .text(let text): .text(text)
                case .yesNo(let yes): .bool(yes)
                case nil: .null
                }
                return .object([
                    "question": .text(rule.question.rawValue), "operator": .text(rule.comparison.rawValue),
                    "value": answer, "description": .text(ListingField.trimmed(rule.description)),
                    "evidence": source.evidence])
            })
        }
        return .object(json)
    }

    private static func json(_ hours: HoursDraft) -> PublishedValue {
        func interval(_ start: String, _ end: String) -> [String: PublishedValue] {
            ["start": .number(Double(minutes(start) ?? 0)), "end": .number(Double(closingMinutes(end) ?? 0))]
        }
        return .object([
            "timezone": .text(ListingField.trimmed(hours.zone)),
            "weekly": .list(hours.weekly.map { row in
                .object(interval(row.start, row.end).merging(["day": .number(Double(row.day))]) { $1 })
            }),
            "exceptions": .list(hours.dates.map { row in
                .object(["date": .text(isoDate(row.date) ?? ""),
                         "intervals": .list(row.intervals.map { .object(interval($0.start, $0.end)) })])
            })])
    }

    /// Only what was changed is checked: the server already took the rest.
    fileprivate func problems(decimalSeparator: String) -> [ServiceProblem] {
        guard !opaque else { return [] }
        let was = published
        var found: [ServiceProblem] = []
        func add(_ field: String, _ issue: ServiceIssue) {
            found.append(ServiceProblem(service: id, field: field, issue: issue))
        }
        if name != was?.name {
            let typed = ListingField.trimmed(name)
            if typed.isEmpty { add("name", .missing) }
            else if typed.utf16.count > ServiceLimit.name { add("name", .tooLong(ServiceLimit.name)) }
        }
        for part in ServicePart.allCases {
            let typed = values[part] ?? ""
            let text = ListingField.trimmed(typed)
            if locked.contains(part) || typed == (was?.values[part] ?? "") || text.isEmpty { continue }
            switch part.kind {
            case .text:
                if text.utf16.count > part.limit { add(part.rawValue, .tooLong(part.limit)) }
            case .list:
                let lines = Self.lines(typed)
                if lines.count > ServiceLimit.lines { add(part.rawValue, .tooManyLines(ServiceLimit.lines)) }
                else if lines.contains(where: { $0.utf16.count > part.limit }) {
                    add(part.rawValue, .lineTooLong(part.limit))
                }
            case .link:
                if ListingField.website.problem(text) != nil { add(part.rawValue, .notALink) }
            case .choice:
                break
            }
        }
        if let hours, hours != was?.hours { Self.check(hours, add) }
        for (index, entry) in rules.enumerated() {
            guard let rule = entry.draft else { continue }
            if let raw = entry.raw, rule == Self.rule(raw) { continue }
            if rule.answer(decimalSeparator: decimalSeparator) == nil {
                add("rule.\(index).value", rule.question.kind == .state ? .badState : .badNumber)
            }
            let description = ListingField.trimmed(rule.description)
            if description.isEmpty { add("rule.\(index).description", .missing) }
            else if description.utf16.count > ServiceLimit.description {
                add("rule.\(index).description", .tooLong(ServiceLimit.description))
            }
        }
        return found
    }

    private static func check(_ hours: HoursDraft, _ add: (String, ServiceIssue) -> Void) {
        let zone = ListingField.trimmed(hours.zone)
        let known = zone.caseInsensitiveCompare("UTC") == .orderedSame
            || TimeZone.knownTimeZoneIdentifiers.contains { $0.caseInsensitiveCompare(zone) == .orderedSame }
        if !known { add("zone", .badZone) }
        for (index, row) in hours.weekly.enumerated() {
            let start = minutes(row.start).flatMap { $0 < 1440 ? $0 : nil }
            let end = closingMinutes(row.end)
            if start == nil { add("weekly.\(index).start", .badTime) }
            if end == nil { add("weekly.\(index).end", .badTime) }
            else if start == end { add("weekly.\(index).end", .sameTime) }
        }
        var seen: Set<String> = []
        for (index, row) in hours.dates.enumerated() {
            if let date = isoDate(row.date) {
                if !seen.insert(date).inserted { add("date.\(index).date", .sameDate) }
            } else {
                add("date.\(index).date", .badDate)
            }
            for (at, times) in row.intervals.enumerated() {
                let start = minutes(times.start)
                let end = closingMinutes(times.end)
                if start == nil { add("date.\(index).\(at).start", .badTime) }
                if end == nil { add("date.\(index).\(at).end", .badTime) }
                else if let start, let end, start >= end { add("date.\(index).\(at).end", .backwards) }
            }
        }
    }

    private static func lines(_ text: String) -> [String] {
        text.components(separatedBy: .newlines).map(ListingField.trimmed).filter { !$0.isEmpty }
    }

    /// Minutes after midnight for "9:30", "0930" or "09:30", up to "24:00".
    static func minutes(_ text: String) -> Int? {
        let typed = ListingField.trimmed(text)
        guard typed.range(of: "^[0-9]{1,2}:?[0-9]{2}\\z", options: .regularExpression) != nil else { return nil }
        let digits = typed.filter { $0 != ":" }
        guard let hour = Int(digits.dropLast(2)), let minute = Int(digits.suffix(2)), minute < 60 else { return nil }
        return hour * 60 + minute <= 1440 ? hour * 60 + minute : nil
    }

    /// A closing time of 00:00 is the midnight that ends the day, as on the web.
    static func closingMinutes(_ text: String) -> Int? { minutes(text).map { $0 == 0 ? 1440 : $0 } }

    /// A date typed as 2026-11-23 or 20261123, in the server's form, or nil when there is no such day.
    static func isoDate(_ text: String) -> String? {
        let typed = ListingField.trimmed(text)
        guard typed.range(of: "^[0-9]{4}-?[0-9]{2}-?[0-9]{2}\\z", options: .regularExpression) != nil else { return nil }
        let digits = typed.filter { $0 != "-" }
        let written = "\(digits.prefix(4))-\(digits.dropFirst(4).prefix(2))-\(digits.suffix(2))"
        let style = Date.ISO8601FormatStyle().year().month().day()
        guard let date = try? Date(written, strategy: style), date.formatted(style) == written else { return nil }
        return written
    }
}

/// A service that the steward and someone else both changed. A nil side removed it.
struct ServiceClash: Equatable, Identifiable {
    let id: String
    let mine, theirs: ServiceDraft?
}

struct ServicesDraft: Equatable {
    var organization = ""
    var services: [ServiceDraft] = []

    init() {}

    /// Nil for a profile this app cannot edit without losing some of it.
    init?(published: PublishedValue?) {
        guard let published, published != .null else { return }
        guard let json = published.object, json["version"] == .number(1), let rows = json["services"]?.list,
              json["organizationName"] == nil || json["organizationName"]?.text != nil else { return nil }
        organization = json["organizationName"]?.text ?? ""
        services = rows.enumerated().map { ServiceDraft(published: $0.element, at: $0.offset) }
    }

    /// The profile to send: `published` with the steward's changes written into it. Ask for `problems` first.
    func json(over published: PublishedValue?, source: ServiceSource, decimalSeparator: String = ".") -> PublishedValue {
        var json = published?.object ?? ["version": .number(1)]
        if organization != (ServicesDraft(published: published)?.organization ?? "") {
            let typed = ListingField.trimmed(organization)
            json["organizationName"] = typed.isEmpty ? nil : .text(typed)
        }
        json["services"] = .list(services.map { $0.json(source, decimalSeparator: decimalSeparator) })
        return .object(json)
    }

    /// `published` is the draft the form started from.
    func problems(over published: ServicesDraft?, decimalSeparator: String = ".") -> [ServiceProblem] {
        var found: [ServiceProblem] = []
        if organization != (published?.organization ?? ""),
           ListingField.trimmed(organization).utf16.count > ServiceLimit.organization {
            found.append(ServiceProblem(service: nil, field: "organization",
                                        issue: .tooLong(ServiceLimit.organization)))
        }
        let changed = services.filter { !(published?.services.contains($0) ?? false) }
        return found + changed.flatMap { $0.problems(decimalSeparator: decimalSeparator) }
    }

    /// The profile the server will store for `next`, worked out as confirmProviderProfile in services/api does: a
    /// detail that is new, changed or reconfirmed is confirmed now, and every other one keeps its earlier evidence.
    static func confirmed(_ next: PublishedValue, over previous: PublishedValue?, reconfirm: Set<String>,
                          now: Date) -> PublishedValue {
        guard var profile = next.object else { return next }
        let style = Date.ISO8601FormatStyle()
        let published = (previous?.object?["services"]?.list ?? []).compactMap(\.object)
        func content(_ part: [String: PublishedValue]) -> [PublishedValue?] {
            let evidence = part["evidence"]?.object
            var value = part
            value["evidence"] = nil
            return [.object(value), evidence?["sourceUrl"], evidence?["sourceName"]]
        }
        profile["services"] = .list((profile["services"]?.list ?? []).map { row in
            guard var service = row.object else { return row }
            let prior = published.first { $0["id"] == service["id"] }
            let force = service["id"]?.text.map(reconfirm.contains) ?? false
            func settle(_ part: [String: PublishedValue], _ old: [String: PublishedValue]?) -> PublishedValue {
                var part = part
                if !force, let old, content(part) == content(old) {
                    part["evidence"] = old["evidence"]
                } else {
                    var evidence = part["evidence"]?.object ?? [:]
                    evidence["reviewStatus"] = .text("reviewed")
                    evidence["confirmedAt"] = .text(now.formatted(style))
                    evidence["expiresAt"] = .text(now.addingTimeInterval(30 * 86_400).formatted(style))
                    part["evidence"] = .object(evidence)
                }
                return .object(part)
            }
            for key in ServicePart.allCases.map(\.rawValue) + ["hours"] {
                if let part = service[key]?.object { service[key] = settle(part, prior?[key]?.object) }
            }
            if let rules = service["eligibility"]?.list {
                let earlier = (prior?["eligibility"]?.list ?? []).compactMap(\.object)
                service["eligibility"] = .list(rules.map { rule in
                    guard let part = rule.object else { return rule }
                    return settle(part, earlier.first { content($0) == content(part) })
                })
            }
            return .object(service)
        })
        return .object(profile)
    }

    /// Carries the steward's changes to `base` over to `theirs`, one whole service at a time: a service only one
    /// side changed takes that side, and one both changed takes what `keepMine` says. Nothing is merged inside a
    /// service. Nil when the published details cannot be edited here.
    static func rebase(base: PublishedValue?, mine: ServicesDraft, theirs: PublishedValue?,
                       keepMine: [String: Bool]) -> (draft: ServicesDraft, clashes: [ServiceClash])? {
        guard let was = ServicesDraft(published: base), var now = ServicesDraft(published: theirs) else { return nil }
        func byID(_ draft: ServicesDraft) -> [String: ServiceDraft] {
            Dictionary(draft.services.map { ($0.id, $0) }) { first, _ in first }
        }
        let before = byID(was), kept = byID(mine), published = byID(now)
        var ids: [String] = []
        for id in (now.services + mine.services + was.services).map(\.id) where !ids.contains(id) { ids.append(id) }
        var clashes: [ServiceClash] = []
        let services = ids.compactMap { id -> ServiceDraft? in
            let old = before[id], ours = kept[id], other = published[id]
            if ours == old { return other }
            if other?.raw?.said == old?.raw?.said { return ours }
            if ours == nil && other == nil { return nil }
            clashes.append(ServiceClash(id: id, mine: ours, theirs: other))
            return keepMine[id] == false ? other : ours
        }
        if mine.organization != was.organization { now.organization = mine.organization }
        now.services = services
        return (now, clashes)
    }
}
