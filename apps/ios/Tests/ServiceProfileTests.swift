import XCTest
@testable import PatchworkCore

private let uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
/// Monday noon where the fictional pantry is.
private let now = Date(timeIntervalSince1970: 1_794_852_000) // 2026-11-16T18:00:00Z

final class ServiceProfileTests: XCTestCase {
    private typealias Object = [String: Any]

    private func evidence(_ changes: Object = [:]) -> Object {
        let usual: Object = [
            "sourceUrl": "https://provider.example.test/hours", "sourceName": "Fictional provider",
            "confirmedAt": "2026-09-01T00:00:00Z", "expiresAt": "2027-09-01T00:00:00Z", "reviewStatus": "reviewed"
        ]
        return usual.merging(changes) { $1 }
    }

    private func rule(_ changes: Object = [:]) -> Object {
        let usual: Object = ["question": "ageYears", "operator": "at-least", "value": 18,
                             "description": "Age 18 or older", "evidence": evidence()]
        return usual.merging(changes) { $1 }
    }

    private func monday(_ changes: Object = [:], checked: Object = [:]) -> Object {
        let value: Object = ["timezone": "America/Chicago", "weekly": [["day": 1, "start": 540, "end": 1020]],
                             "exceptions": [Any]()]
        return ["evidence": evidence(checked), "value": value.merging(changes) { $1 }]
    }

    private func published(_ json: Any) throws -> PublishedValue {
        try JSONDecoder().decode(PublishedValue.self, from: JSONSerialization.data(withJSONObject: json, options: .fragmentsAllowed))
    }

    private func profile(_ services: [Any]) throws -> ServiceProfile {
        try XCTUnwrap(ServiceProfile.read(own: published(["version": 1, "services": services]), reviewed: nil))
    }

    private func one(_ parts: Object) throws -> ListedService {
        let usual: Object = ["id": "fictional", "name": "Fictional service"]
        return try XCTUnwrap(profile([usual.merging(parts) { $1 }]).services.first)
    }

    // MARK: The shared case table

    /// The expected values come from packages/shared; resource-profile.mobile-cases.test.ts checks them there.
    /// The phone is far from every place in the table, which must not matter.
    func testEverySharedCaseMatchesTheWebApp() throws {
        let zone = NSTimeZone.default
        NSTimeZone.default = try XCTUnwrap(TimeZone(identifier: "Pacific/Kiritimati"))
        defer { NSTimeZone.default = zone }
        let data = Data(try StubServer.fixture("service-details-cases").utf8)
        let cases = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [Object])
        XCTAssertGreaterThanOrEqual(cases.count, 108)
        var checked = 0
        for item in cases {
            let name = try XCTUnwrap(item["name"] as? String)
            let expected = try XCTUnwrap(item["expected"] as? Object)
            // A new kind of input or expectation must be checked here, not passed over.
            XCTAssertEqual(Set(item.keys), ["name", "now", "service", "answers", "expected"], name)
            XCTAssertEqual(Set(expected.keys), ["schedule", "nextOpening", "match", "rules", "questions", "notCurrent"], name)
            let at = try XCTUnwrap(PublicTime.date(try XCTUnwrap(item["now"] as? String)), name)
            let decoded = try profile([try XCTUnwrap(item["service"])])
            let service = try XCTUnwrap(decoded.services.first, name)
            XCTAssertFalse(service.incomplete, name)

            var answers: [ServiceQuestion: RuleAnswer] = [:]
            for (wire, value) in try XCTUnwrap(published(try XCTUnwrap(item["answers"])).object) {
                let question = try XCTUnwrap(ServiceQuestion(rawValue: wire), name)
                switch value {
                case .number(let number): answers[question] = .number(number)
                case .text(let text): answers[question] = .text(text)
                case .bool(let bool): answers[question] = .yesNo(bool)
                default: XCTFail("\(name): an answer this test cannot give")
                }
            }

            let schedule = switch service.schedule(at: at, now: at) {
            case .open: "scheduled-open"
            case .closed: "scheduled-closed"
            case .unknown: "unknown"
            }
            XCTAssertEqual(schedule, expected["schedule"] as? String, name)
            let opening = try XCTUnwrap(expected["nextOpening"], name)
            XCTAssertEqual(service.nextOpening(after: at), try (opening as? String).map { try XCTUnwrap(PublicTime.date($0)) }, name)
            XCTAssertTrue(opening is String || opening is NSNull, name)

            let match = service.evaluate(answers, at: at)
            let outcome = switch match.status {
            case .potentialMatch: "potential-match"
            case .notMet: "requirement-not-met"
            case .moreInformation: "more-information"
            }
            XCTAssertEqual(outcome, expected["match"] as? String, name)
            XCTAssertEqual(match.rules.map { status -> String in
                switch status {
                case .met: "met"
                case .notMet: "not-met"
                case .unknown: "unknown"
                }
            }, expected["rules"] as? [String], name)
            XCTAssertEqual(decoded.questions(at: at).map(\.rawValue), expected["questions"] as? [String], name)

            var notCurrent = ServiceFactKey.allCases.filter { service.facts[$0]?.evidence.current(at: at) == false }
                .map(\.rawValue)
            if service.application?.evidence.current(at: at) == false { notCurrent.append("applicationUrl") }
            if service.hours?.evidence.current(at: at) == false { notCurrent.append("hours") }
            XCTAssertEqual(notCurrent, expected["notCurrent"] as? [String], name)
            checked += 1
        }
        XCTAssertEqual(checked, cases.count)
    }

    // MARK: The server's answer

    func testTheListingCarriesTheProvidersOwnProfileOrTheReviewedOne() throws {
        func listing(_ name: String) throws -> ResourceListing {
            try ResourceListing.decode(Data(try StubServer.fixture(name).utf8), uri: uri, now: now)
        }
        let own = try XCTUnwrap(listing("listing-detail-services").services)
        XCTAssertFalse(own.fromWebsite)
        XCTAssertFalse(own.unreadable)
        XCTAssertEqual(own.organizationName, "Fictional Community Kitchen")
        let pantry = try XCTUnwrap(own.services.first)
        XCTAssertFalse(pantry.incomplete)
        XCTAssertEqual(pantry.hours?.value?.zoneName, "America/Chicago")
        XCTAssertEqual(pantry.hours?.value?.exceptions.count, 2)
        XCTAssertEqual(pantry.facts[.appointment]?.values, ["required"])
        XCTAssertEqual(pantry.application?.values, ["https://resources.example.test/apply"])
        // The expired veteran rule is not asked.
        XCTAssertEqual(own.questions(at: now), [.ageYears, .state])

        XCTAssertEqual(try listing("listing-detail-reviewed-services").services?.fromWebsite, true)
        XCTAssertNil(try listing("listing-detail").services)
        XCTAssertNil(ServiceProfile.read(own: .null, reviewed: .null))
    }

    func testAProfileThisAppCannotReadSaysSoAndAsksNothing() throws {
        let sent: [Any] = [["version": 2, "services": [Any]()], "new", ["version": 1]]
        for value in sent {
            let read = try XCTUnwrap(ServiceProfile.read(own: published(value), reviewed: nil))
            XCTAssertTrue(read.unreadable)
            XCTAssertTrue(read.services.isEmpty)
            XCTAssertTrue(read.questions(at: now).isEmpty)
        }
        XCTAssertTrue(try profile(["new"]).unreadable)
    }

    func testRulesFromANewerServerNeverMatchOrFailAPerson() throws {
        let changes: [Object] = [["question": "residency"], ["operator": "not-equals"], ["value": "eighteen"],
                                 ["value": true], ["unless": "veteran"], ["value": NSNull()]]
        for change in changes {
            let service = try one(["eligibility": [rule(), rule(change)]])
            XCTAssertTrue(service.incomplete, "\(change)")
            let match = service.evaluate([.ageYears: .number(40)], at: now)
            XCTAssertEqual(match, ServiceMatch(status: .moreInformation, rules: [.met, .unknown]), "\(change)")
            XCTAssertEqual(service.evaluate([.ageYears: .number(17)], at: now).rules, [.notMet, .unknown], "\(change)")
        }
        // A yes/no rule must not read 1 as yes.
        let number = try one(["eligibility": [rule(["question": "veteran", "operator": "equals", "value": 1])]])
        XCTAssertNil(number.rules.first?.test)
        // A rule in a shape of its own, a requirement kind of its own and a part that is not a list.
        let added: [Object] = [["eligibility": [rule(), "new"] as [Any]], ["eligibility": [rule(), ["kind": "residency"]] as [Any]],
                               ["eligibility": [rule()], "waitlist": Object()], ["eligibility": Object()]]
        for parts in added {
            let service = try one(parts)
            XCTAssertEqual(service.evaluate([.ageYears: .number(40)], at: now).status, .moreInformation, "\(parts)")
        }
    }

    func testUnreadableValuesAreUnknownAndNeverOpen() throws {
        func fact(_ value: Any, _ checked: Object = [:]) -> Object { ["value": value, "evidence": evidence(checked)] }
        let odd = try one([
            "appointment": fact("lottery"), "languages": fact("English"), "documents": fact(["card", 2] as [Any]),
            "cost": fact("Free", ["reviewStatus": "retracted"]), "delivery": "remote",
            "applicationUrl": fact("javascript:alert(1)")
        ])
        XCTAssertTrue(odd.incomplete)
        XCTAssertNil(try XCTUnwrap(odd.facts[.appointment]).values)
        XCTAssertNil(try XCTUnwrap(odd.facts[.languages]).values)
        XCTAssertNil(try XCTUnwrap(odd.facts[.documents]).values)
        XCTAssertNil(odd.facts[.delivery])
        XCTAssertEqual(odd.facts[.cost]?.evidence.current(at: now), false)
        XCTAssertNil(try XCTUnwrap(odd.application).values)

        // A value this app cannot read does not change what the rules say.
        let oddFact = try one(["eligibility": [rule()], "appointment": fact("lottery")])
        XCTAssertTrue(oddFact.incomplete)
        XCTAssertEqual(oddFact.evaluate([.ageYears: .number(40)], at: now).status, .potentialMatch)

        XCTAssertEqual(try one(["hours": monday()]).schedule(at: now, now: now), .open)
        let changes: [Object] = [
            ["timezone": "Mars/Olympus"], ["everyOtherWeek": true], ["exceptions": NSNull()],
            ["weekly": [["day": 1, "start": 540, "end": 1020, "monthly": 1]]],
            ["weekly": [["day": 7, "start": 540, "end": 1020]]],
            ["weekly": [["day": 1, "start": 540.5, "end": 1020]]],
            ["exceptions": [["date": "2026-02-30", "intervals": [Any]()] as Object]]
        ]
        for change in changes {
            let service = try one(["hours": monday(change)])
            XCTAssertTrue(service.incomplete, "\(change)")
            XCTAssertEqual(service.schedule(at: now, now: now), .unknown, "\(change)")
            XCTAssertNil(service.nextOpening(after: now), "\(change)")
        }
    }

    func testTodaysOwnHoursAreMarkedOnlyWhileTheyAreCurrent() throws {
        let closed: Object = ["exceptions": [["date": "2026-11-16", "intervals": [Any]()] as Object]]
        XCTAssertTrue(try one(["hours": monday(closed)]).changedToday(now: now))
        XCTAssertFalse(try one(["hours": monday()]).changedToday(now: now))
        XCTAssertFalse(try one(["hours": monday(closed, checked: ["reviewStatus": "pending"])]).changedToday(now: now))
    }

    // MARK: The check

    func testOnlyWholeAnswersCount() {
        XCTAssertEqual(ServiceQuestion.annualIncome.answer(" 1500.5 "), .number(1500.5))
        XCTAssertEqual(ServiceQuestion.annualIncome.answer("1500,5", decimalSeparator: ","), .number(1500.5))
        // The other sign could be a thousands mark.
        XCTAssertNil(ServiceQuestion.annualIncome.answer("1.500", decimalSeparator: ","))
        for text in ["", "-1", "1,500", "1e3", "NaN", "Infinity", "twelve", String(repeating: "9", count: 400)] {
            XCTAssertNil(ServiceQuestion.ageYears.answer(text), text)
        }
        XCTAssertEqual(ServiceQuestion.state.answer("il"), .text("IL"))
        for text in ["", "I", "ILL", "1L"] { XCTAssertNil(ServiceQuestion.state.answer(text), text) }
        XCTAssertEqual(ServiceQuestion.veteran.answer("false"), .yesNo(false))
        XCTAssertNil(ServiceQuestion.veteran.answer(""))
    }

    func testShowingOrHidingTheCheckForgetsItsAnswers() {
        var check = EligibilityCheck()
        check.toggle()
        check.typed = [.ageYears: "40", .state: "i", .veteran: ""]
        XCTAssertEqual(check.answers(decimalSeparator: "."), [.ageYears: .number(40)])
        check.toggle()
        XCTAssertEqual(check, EligibilityCheck())
        check.toggle()
        XCTAssertTrue(check.shown)
        XCTAssertTrue(check.typed.isEmpty)
    }

    // MARK: Times

    func testTimesAreThePlacesOnA12Or24HourClock() throws {
        let zone = NSTimeZone.default
        NSTimeZone.default = try XCTUnwrap(TimeZone(identifier: "Asia/Tokyo"))
        defer { NSTimeZone.default = zone }
        let place = try XCTUnwrap(TimeZone(identifier: "America/Chicago"))
        let opening = try XCTUnwrap(PublicTime.date("2026-11-23T19:00:00Z"))
        func written(_ cycle: Locale.HourCycle, _ language: String = "en_US") -> String {
            var components = Locale.Components(identifier: language)
            components.hourCycle = cycle
            return ServiceTime.moment(opening, zone: place, locale: Locale(components: components))
        }
        let twelve = written(.oneToTwelve)
        XCTAssertTrue(twelve.contains("Monday") && twelve.contains("23"), twelve)
        XCTAssertTrue(twelve.contains("1:00") && twelve.contains("PM"), twelve)
        let day = written(.zeroToTwentyThree)
        XCTAssertTrue(day.contains("13:00") && !day.contains("PM"), day)
        XCTAssertTrue(written(.zeroToTwentyThree, "es_US").contains("lunes"), written(.zeroToTwentyThree, "es_US"))

        XCTAssertEqual(ServiceTime.clock(540), "09:00")
        XCTAssertEqual(ServiceTime.clock(1440), "24:00")
        // A published date stays that date west and east of Greenwich.
        XCTAssertEqual(ServiceTime.day(20_780, locale: Locale(identifier: "en_US")), "Nov 23, 2026")
    }
}
