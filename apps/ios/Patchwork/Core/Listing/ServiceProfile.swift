import Foundation

// The rules of packages/shared/src/resource-profile.ts. The case table in
// packages/mobile-contracts/fixtures/service-details-cases.json runs against this and the other apps.
// Anything a newer server adds is read as unknown: never as open and never as a pass.

/// A published value in any shape, so that a new shape is noticed instead of failing the listing.
enum PublishedValue: Decodable, Equatable {
    case null, bool(Bool), number(Double), text(String), list([PublishedValue]), object([String: PublishedValue])

    init(from decoder: Decoder) throws {
        let value = try decoder.singleValueContainer()
        if value.decodeNil() {
            self = .null
        } else if let bool = try? value.decode(Bool.self) {
            self = .bool(bool)
        } else if let number = try? value.decode(Double.self) {
            self = .number(number)
        } else if let text = try? value.decode(String.self) {
            self = .text(text)
        } else if let list = try? value.decode([PublishedValue].self) {
            self = .list(list)
        } else {
            self = .object(try value.decode([String: PublishedValue].self))
        }
    }

    var bool: Bool? { if case .bool(let value) = self { value } else { nil } }
    var number: Double? { if case .number(let value) = self { value } else { nil } }
    var text: String? { if case .text(let value) = self { value } else { nil } }
    var list: [PublishedValue]? { if case .list(let value) = self { value } else { nil } }
    var object: [String: PublishedValue]? { if case .object(let value) = self { value } else { nil } }
}

struct ServiceEvidence: Equatable {
    var sourceName = ""
    var sourceURL = ""
    var confirmedAt, expiresAt: Date?
    var reviewed = false

    func current(at now: Date) -> Bool {
        guard reviewed, let confirmedAt, let expiresAt else { return false }
        return confirmedAt <= now && expiresAt > now
    }
}

enum ServiceFactKey: String, CaseIterable {
    case delivery, serviceArea, eligibilityNotes, cost, languages, accessibility, documents, appointment
}

/// One published value. `values` is nil when this app cannot read it.
struct ServiceFact: Equatable {
    let values: [String]?
    let evidence: ServiceEvidence
}

/// Minutes after midnight. A weekly interval that ends before it starts runs into the next day.
struct ServiceInterval: Equatable {
    let start, end: Int
}

/// `day` counts from Sunday, which is 0.
struct WeeklyHours: Equatable {
    let day: Int
    let interval: ServiceInterval
}

/// Calendar dates are counted in days since 1 January 1970. `zone` is nil for a time zone this phone does not know.
struct ServiceHours: Equatable {
    let zoneName: String
    let zone: TimeZone?
    let weekly: [WeeklyHours]
    let exceptions: [Int: [ServiceInterval]]
}

struct HoursFact: Equatable {
    let value: ServiceHours?
    let evidence: ServiceEvidence
}

enum ServiceQuestion: String, CaseIterable {
    case ageYears, householdSize, annualIncome, state, veteran, pregnantOrPostpartum

    enum Kind { case number, state, yesNo }

    var kind: Kind {
        switch self {
        case .ageYears, .householdSize, .annualIncome: .number
        case .state: .state
        case .veteran, .pregnantOrPostpartum: .yesNo
        }
    }

    /// What typed or chosen text means. Nil is a skipped question. A number takes the phone's decimal
    /// sign, which its keypad types; the other sign could be a thousands mark, so it is not guessed.
    func answer(_ text: String, decimalSeparator: String = ".") -> RuleAnswer? {
        switch kind {
        case .number:
            let typed = text.trimmingCharacters(in: .whitespacesAndNewlines)
            let pattern = decimalSeparator == "," ? "^[0-9]+(,[0-9]+)?\\z" : "^[0-9]+(\\.[0-9]+)?\\z"
            guard typed.range(of: pattern, options: .regularExpression) != nil,
                  let value = Double(typed.replacingOccurrences(of: ",", with: ".")), value.isFinite else { return nil }
            return .number(value)
        case .state:
            return text.range(of: "^[A-Za-z]{2}\\z", options: .regularExpression) == nil ? nil : .text(text.uppercased())
        case .yesNo:
            return Bool(text).map(RuleAnswer.yesNo)
        }
    }
}

/// An answer, or what a rule compares it with.
enum RuleAnswer: Equatable {
    case number(Double), text(String), yesNo(Bool)
}

enum RuleOperator: String {
    case equals
    case atMost = "at-most"
    case atLeast = "at-least"
}

struct RuleTest: Equatable {
    let question: ServiceQuestion
    let comparison: RuleOperator
    let value: RuleAnswer
}

/// `test` is nil for a rule this app cannot read.
struct ServiceRule: Equatable {
    let description: String
    let test: RuleTest?
    let evidence: ServiceEvidence
}

enum ServiceSchedule { case open, closed, unknown }
enum RuleStatus { case met, notMet, unknown }
enum MatchStatus { case potentialMatch, notMet, moreInformation }

struct ServiceMatch: Equatable {
    let status: MatchStatus
    let rules: [RuleStatus]
}

/// `incomplete` is set when some of what the server published cannot be shown. `moreRequirements` is set
/// when part of that could be a requirement this app does not know about.
struct ListedService: Equatable {
    var id = ""
    var name = ""
    var facts: [ServiceFactKey: ServiceFact] = [:]
    var hours: HoursFact?
    var application: ServiceFact?
    var rules: [ServiceRule] = []
    var incomplete = false
    var moreRequirements = false

    func evaluate(_ answers: [ServiceQuestion: RuleAnswer], at now: Date) -> ServiceMatch {
        let statuses = rules.map { rule -> RuleStatus in
            guard let test = rule.test, rule.evidence.current(at: now), let answer = answers[test.question] else { return .unknown }
            switch (answer, test.value, test.comparison) {
            case (.number(let given), .number(let limit), .atMost): return given <= limit ? .met : .notMet
            case (.number(let given), .number(let limit), .atLeast): return given >= limit ? .met : .notMet
            case (.number, .number, .equals), (.text, .text, .equals), (.yesNo, .yesNo, .equals):
                return answer == test.value ? .met : .notMet
            default: return .unknown
            }
        }
        if statuses.contains(.notMet) { return ServiceMatch(status: .notMet, rules: statuses) }
        let unsure = statuses.isEmpty || statuses.contains(.unknown) || moreRequirements
        return ServiceMatch(status: unsure ? .moreInformation : .potentialMatch, rules: statuses)
    }

    /// Whether the published hours have the service open at `instant`, in its own time zone.
    func schedule(at instant: Date, now: Date) -> ServiceSchedule {
        guard let hours, let value = hours.value, let zone = value.zone,
              hours.evidence.current(at: now), let expiresAt = hours.evidence.expiresAt, expiresAt > instant
        else { return .unknown }
        let local = Self.localTime(instant, zone)
        let today = local.day
        let minute = local.minute
        // 1 January 1970 was a Thursday.
        let weekday = (today + 4) % 7
        if let special = value.exceptions[today] {
            return special.contains { minute >= $0.start && minute < $0.end } ? .open : .closed
        }
        // A date with its own hours also ends the night that started before it.
        let nightBefore = value.exceptions[today - 1] == nil
        let open = value.weekly.contains { weekly in
            let overnight = weekly.interval.start > weekly.interval.end
            if weekly.day == weekday && minute >= weekly.interval.start && (overnight || minute < weekly.interval.end) {
                return true
            }
            return nightBefore && weekly.day == (weekday + 6) % 7 && overnight && minute < weekly.interval.end
        }
        return open ? .open : .closed
    }

    /// When a service that is closed now is next scheduled to open, while its published hours still hold.
    func nextOpening(after now: Date) -> Date? {
        guard schedule(at: now, now: now) == .closed, let value = hours?.value,
              !value.weekly.isEmpty || value.exceptions.values.contains(where: { !$0.isEmpty }) else { return nil }
        var instant = Date(timeIntervalSince1970: (now.timeIntervalSince1970 / 60).rounded(.down) * 60)
        // Stepping through the minutes of 31 days follows the status rules exactly, clock changes included.
        for _ in 0..<(31 * 24 * 60) {
            instant += 60
            switch schedule(at: instant, now: now) {
            case .open: return instant
            case .unknown: return nil
            case .closed: continue
            }
        }
        return nil
    }

    /// Set when today, where the service is, has its own hours in place of the weekly ones.
    func changedToday(now: Date) -> Bool {
        guard let hours, hours.evidence.current(at: now), let value = hours.value, let zone = value.zone else { return false }
        return value.exceptions[Self.localTime(now, zone).day] != nil
    }

    /// The date and the minute of that date that a clock in `zone` shows.
    private static func localTime(_ instant: Date, _ zone: TimeZone) -> (day: Int, minute: Int) {
        let seconds = Int((instant.timeIntervalSince1970 + Double(zone.secondsFromGMT(for: instant))).rounded(.down))
        let day = seconds / 86_400
        return (day, (seconds - day * 86_400) / 60)
    }
}

/// `fromWebsite` marks facts a reviewer copied from the provider's website.
struct ServiceProfile: Equatable {
    var organizationName = ""
    var services: [ListedService] = []
    var fromWebsite = false
    var unreadable = false

    /// The questions that current rules ask, in the order the services list them.
    func questions(at now: Date) -> [ServiceQuestion] {
        var asked: [ServiceQuestion] = []
        for rule in services.flatMap(\.rules) where rule.evidence.current(at: now) {
            if let question = rule.test?.question, !asked.contains(question) { asked.append(question) }
        }
        return asked
    }

    /// The provider's own profile, or else the reviewed one. Nil when the listing has neither.
    static func read(own: PublishedValue?, reviewed: PublishedValue?) -> ServiceProfile? {
        let mine = own == .null ? nil : own
        let theirs = reviewed == .null ? nil : reviewed
        guard let sent = mine ?? theirs else { return nil }
        var profile = ServiceProfile(fromWebsite: mine == nil)
        guard let object = sent.object, object["version"] == .number(1), let services = object["services"]?.list else {
            profile.unreadable = true
            return profile
        }
        profile.organizationName = object["organizationName"]?.text ?? ""
        profile.services = services.compactMap { $0.object.map(service) }
        profile.unreadable = profile.services.count != services.count
        return profile
    }

    private static func service(_ json: [String: PublishedValue]) -> ListedService {
        var service = ListedService(id: json["id"]?.text ?? "", name: json["name"]?.text ?? "")
        let known = ["id", "name", "hours", "applicationUrl", "eligibility"] + ServiceFactKey.allCases.map(\.rawValue)
        let eligibility = present(json["eligibility"])
        service.moreRequirements = !json.keys.allSatisfy(known.contains) || (eligibility != nil && eligibility?.list == nil)
        service.incomplete = service.moreRequirements

        /// A published part, or nil. One that is not an object cannot be shown.
        func part(_ key: String) -> [String: PublishedValue]? {
            guard let value = present(json[key]) else { return nil }
            if value.object == nil { service.incomplete = true }
            return value.object
        }
        for key in ServiceFactKey.allCases {
            guard let fact = part(key.rawValue) else { continue }
            service.facts[key] = ServiceFact(values: values(key, fact["value"]), evidence: evidence(fact["evidence"]))
        }
        if let fact = part("applicationUrl") {
            let link = fact["value"]?.text.flatMap(ResourceListing.webLink)
            service.application = ServiceFact(values: link.map { [$0.absoluteString] }, evidence: evidence(fact["evidence"]))
        }
        if let fact = part("hours") {
            service.hours = HoursFact(value: hours(fact["value"]?.object), evidence: evidence(fact["evidence"]))
        }
        service.rules = (eligibility?.list ?? []).map { rule($0.object ?? [:]) }
        if service.facts.values.contains(where: { $0.values == nil })
            || (service.application != nil && service.application?.values == nil)
            || (service.hours != nil && service.hours?.value?.zone == nil)
            || service.rules.contains(where: { $0.test == nil }) {
            service.incomplete = true
        }
        return service
    }

    private static func present(_ value: PublishedValue?) -> PublishedValue? { value == .null ? nil : value }

    private static func evidence(_ value: PublishedValue?) -> ServiceEvidence {
        let json = value?.object ?? [:]
        return ServiceEvidence(
            sourceName: json["sourceName"]?.text ?? "", sourceURL: json["sourceUrl"]?.text ?? "",
            confirmedAt: json["confirmedAt"]?.text.flatMap(PublicTime.date),
            expiresAt: json["expiresAt"]?.text.flatMap(PublicTime.date),
            reviewed: json["reviewStatus"]?.text == "reviewed")
    }

    private static func values(_ key: ServiceFactKey, _ value: PublishedValue?) -> [String]? {
        switch key {
        case .languages, .accessibility, .documents:
            guard let items = value?.list else { return nil }
            let texts = items.compactMap(\.text)
            return texts.count == items.count ? texts : nil
        case .delivery:
            return value?.text.flatMap { ["in-person", "remote", "hybrid"].contains($0) ? [$0] : nil }
        case .appointment:
            return value?.text.flatMap { ["required", "recommended", "walk-in"].contains($0) ? [$0] : nil }
        case .serviceArea, .eligibilityNotes, .cost:
            return value?.text.map { [$0] }
        }
    }

    private static func rule(_ json: [String: PublishedValue]) -> ServiceRule {
        let question = json["question"]?.text.flatMap(ServiceQuestion.init(rawValue:))
        let comparison = json["operator"]?.text.flatMap(RuleOperator.init(rawValue:))
        let sent = json["value"]
        let value: RuleAnswer? = switch question?.kind {
        case .number: sent?.number.map(RuleAnswer.number)
        case .state: sent?.text.map(RuleAnswer.text)
        case .yesNo: sent?.bool.map(RuleAnswer.yesNo)
        case nil: nil
        }
        // A key this app does not know could narrow the rule, so such a rule is not applied.
        var test: RuleTest?
        if let question, let comparison, let value, question.kind == .number || comparison == .equals,
           json.keys.allSatisfy(["question", "operator", "value", "description", "evidence"].contains) {
            test = RuleTest(question: question, comparison: comparison, value: value)
        }
        return ServiceRule(description: json["description"]?.text ?? "", test: test, evidence: evidence(json["evidence"]))
    }

    /// Nil for hours in a shape this app does not know, such as a new kind of repeat.
    private static func hours(_ json: [String: PublishedValue]?) -> ServiceHours? {
        func only(_ row: [String: PublishedValue], _ keys: [String]) -> Bool { row.keys.allSatisfy(keys.contains) }
        func whole(_ value: PublishedValue?, in range: ClosedRange<Int>) -> Int? {
            guard let number = value?.number, number.rounded() == number,
                  number >= Double(range.lowerBound), number <= Double(range.upperBound) else { return nil }
            return Int(number)
        }
        func interval(_ row: [String: PublishedValue]) -> ServiceInterval? {
            guard let start = whole(row["start"], in: 0...1440), let end = whole(row["end"], in: 0...1440) else { return nil }
            return ServiceInterval(start: start, end: end)
        }
        guard let json, only(json, ["timezone", "weekly", "exceptions"]), let name = json["timezone"]?.text,
              let weeklyRows = json["weekly"]?.list, let exceptionRows = json["exceptions"]?.list else { return nil }
        var weekly: [WeeklyHours] = []
        for item in weeklyRows {
            guard let row = item.object, only(row, ["day", "start", "end"]), let day = whole(row["day"], in: 0...6),
                  let hours = interval(row) else { return nil }
            weekly.append(WeeklyHours(day: day, interval: hours))
        }
        var exceptions: [Int: [ServiceInterval]] = [:]
        for item in exceptionRows {
            guard let row = item.object, only(row, ["date", "intervals"]), let date = row["date"]?.text.flatMap(day),
                  let items = row["intervals"]?.list else { return nil }
            var intervals: [ServiceInterval] = []
            for entry in items {
                guard let times = entry.object, only(times, ["start", "end"]), let hours = interval(times) else { return nil }
                intervals.append(hours)
            }
            exceptions[date] = intervals
        }
        return ServiceHours(zoneName: name, zone: zone(name), weekly: weekly, exceptions: exceptions)
    }

    /// The web accepts a zone name in any letter case.
    private static func zone(_ name: String) -> TimeZone? {
        let listed = TimeZone.knownTimeZoneIdentifiers.first { $0.caseInsensitiveCompare(name) == .orderedSame }
        return TimeZone(identifier: listed ?? name)
    }

    /// A real calendar date written as year, month and day.
    private static func day(_ text: String) -> Int? {
        let style = Date.ISO8601FormatStyle().year().month().day()
        guard let date = try? Date(text, strategy: style), date.formatted(style) == text else { return nil }
        return Int(date.timeIntervalSince1970 / 86_400)
    }
}

/// The check on one listing's screen. It lives in that screen's memory only: it is not stored,
/// sent or printed.
struct EligibilityCheck: Equatable {
    private(set) var shown = false
    var typed: [ServiceQuestion: String] = [:]

    /// Showing or hiding the check starts it empty.
    mutating func toggle() {
        shown.toggle()
        typed = [:]
    }

    func answers(decimalSeparator: String) -> [ServiceQuestion: RuleAnswer] {
        var answers: [ServiceQuestion: RuleAnswer] = [:]
        for (question, text) in typed {
            answers[question] = question.answer(text, decimalSeparator: decimalSeparator)
        }
        return answers
    }
}

/// Times as the screen writes them. A moment is written for the place, never for the phone's time zone.
enum ServiceTime {
    static func clock(_ minutes: Int) -> String {
        String(format: "%02d:%02d", minutes / 60, minutes % 60)
    }

    /// A moment with its weekday, on the phone's 12- or 24-hour clock.
    static func moment(_ date: Date, zone: TimeZone, locale: Locale) -> String {
        date.formatted(Date.FormatStyle(date: .complete, time: .shortened, locale: locale, timeZone: zone))
    }

    static func day(_ date: Date, zone: TimeZone, locale: Locale) -> String {
        date.formatted(Date.FormatStyle(date: .abbreviated, time: .omitted, locale: locale, timeZone: zone))
    }

    /// A published calendar date, which has no time zone of its own.
    static func day(_ day: Int, locale: Locale) -> String {
        self.day(Date(timeIntervalSince1970: Double(day) * 86_400), zone: .gmt, locale: locale)
    }
}
