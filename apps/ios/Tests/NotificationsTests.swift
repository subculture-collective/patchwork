import XCTest
@testable import PatchworkCore

private let me = "did:plc:fictional-member"
private let first = "7d1f3c52-0000-4000-8000-000000000101"

/// Answers as the server does, from the shared fixtures. A path in `failures` is refused with that code.
@MainActor
private final class NotificationServer {
    var failures: [String: (Int, String)] = [:]
    var offline = false
    var list: [String: String] = [:]
    var channels = "active"

    init() throws {
        list["archived"] = try StubServer.fixture("notification-list-archived")
        StubServer.calls = []
        StubServer.answer = { [unowned self] in try self.respond($0) }
    }

    var changes: [StubServer.Call] { StubServer.calls.filter { $0.method != "GET" } }
    var sent: [String] { changes.map { "\($0.method) \($0.path.dropFirst(4))" } }

    private func part(_ fixture: String, _ name: String) throws -> String {
        let all = try JSONSerialization.jsonObject(with: Data(StubServer.fixture(fixture).utf8)) as? [String: Any]
        return String(decoding: try JSONSerialization.data(withJSONObject: XCTUnwrap(all?[name])), as: UTF8.self)
    }

    private func respond(_ call: StubServer.Call) throws -> (Int, String) {
        if offline { throw URLError(.notConnectedToInternet) }
        let path = String(call.path.dropFirst(4).prefix { $0 != "?" }), route = "\(call.method) \(path)"
        if let (status, code) = failures[route] { return (status, #"{"error":{"code":"\#(code)","message":"private canary"}}"#) }
        switch route {
        case "GET /notifications":
            let query = URLComponents(string: call.path)?.queryItems ?? []
            let filter = query.first { $0.name == "filter" }?.value ?? ""
            if query.contains(where: { $0.name == "cursor" }) {
                return (200, #"{"items":[],"total":4,"unread":2}"#)
            }
            return (200, try list[filter] ?? StubServer.fixture("notification-list"))
        case "POST /notifications/read": return (200, try part("notification-changes", "read"))
        case "POST /notifications/read-all": return (200, try part("notification-changes", "readAll"))
        case "POST /notifications/archive": return (200, try part("notification-changes", "archived"))
        case "GET /notifications/channels": return (200, try part("notification-channels", channels))
        case "POST /notifications/email": return (200, try part("notification-email", "requested"))
        case "POST /notifications/email/confirm": return (200, try part("notification-email", "confirmed"))
        case "DELETE /notifications/email": return (200, try part("notification-email", "disabled"))
        case "GET /account/preferences": return (200, Self.preferences)
        case "PUT /account/preferences": return (200, "{}")
        case "POST /notifications/installations": return (200, try StubServer.fixture("notification-installation-registered"))
        case "DELETE /notifications/installations": return (200, try StubServer.fixture("notification-installation-removed"))
        default:
            XCTFail("Unexpected \(route)")
            return (404, "{}")
        }
    }

    static let preferences = """
    {"preferences":{"audience":"authenticated","language":"es","notifications":{"inApp":true,"email":false,"push":false},
    "location":{"sharing":"hidden","noPermanentAddress":true}}}
    """
}

@MainActor
private func api() -> MemberAPI { MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}) }

@MainActor
final class NotificationsTests: XCTestCase {
    private var server: NotificationServer!
    private var unread: UnreadCount!
    private var model: NotificationsModel!

    override func setUp() async throws {
        server = try NotificationServer()
        unread = UnreadCount()
        model = NotificationsModel(api: NotificationsAPI(api: api()), did: me, unread: unread)
    }

    private func page(_ actionUrl: String, read: Bool = false) -> String {
        """
        {"items":[{"id":"\(first)","title":"Fictional","body":"Fictional","read":\(read),"archived":false,"actionUrl":"\(actionUrl)",
        "createdAt":"2026-12-20T15:00:00.000Z"}],"total":1,"unread":1}
        """
    }

    func testTheListItsFiltersAndPages() async {
        await model.reload()
        XCTAssertEqual(StubServer.calls.first?.path, "/api/notifications?filter=all&limit=20")
        XCTAssertEqual(model.items?.map(\.title), ["New message", "New offer", "Group invitation"])
        XCTAssertEqual([model.total, unread.value], [4, 2])
        XCTAssertNotNil(model.next)
        await model.more()
        XCTAssertTrue(StubServer.calls.last!.path.hasSuffix("cursor=7d1f3c52-0000-4000-8000-000000000103"))
        XCTAssertEqual(model.items?.count, 3)
        XCTAssertNil(model.next)
        await model.show(.archived)
        XCTAssertEqual(model.items?.map(\.archived), [true])
    }

    func testChangesReadTheListAgainAndSayWhatHappened() async {
        await model.reload()
        let item = model.items![0]
        await model.mark(item, read: true)
        XCTAssertEqual(model.notice, "notifications.markedRead")
        XCTAssertEqual(server.changes[0].body["notificationId"] as? String, first)
        XCTAssertEqual(server.changes[0].body["read"] as? Bool, true)
        await model.mark(item, read: false)
        XCTAssertEqual(model.notice, "notifications.markedUnread")
        await model.markAllRead()
        XCTAssertEqual(model.notice, "notifications.markedAll")
        await model.archive(item)
        XCTAssertEqual(model.notice, "notifications.archived")
        XCTAssertEqual(server.sent, ["POST /notifications/read", "POST /notifications/read", "POST /notifications/read-all",
                                     "POST /notifications/archive"])
        XCTAssertEqual(Set(server.changes.map { $0.headers["Idempotency-Key"] }).count, 4)
    }

    func testARefusedChangeKeepsItsKeyAndTheListSaysWhy() async {
        await model.reload()
        let item = model.items![0]
        server.failures["POST /notifications/archive"] = (404, "NOTIFICATION_NOT_FOUND")
        await model.archive(item)
        XCTAssertEqual(model.notice, "notifications.gone")
        XCTAssertNotNil(model.items)
        server.failures = [:]
        await model.archive(item)
        XCTAssertEqual(Set(server.changes.map { $0.headers["Idempotency-Key"] }).count, 1)
        await model.archive(item)
        XCTAssertEqual(Set(server.changes.map { $0.headers["Idempotency-Key"] }).count, 2)
    }

    func testWithoutAConnectionTheListStaysAndARefusalClearsIt() async {
        await model.reload()
        server.offline = true
        await model.reload()
        XCTAssertEqual(model.failure, "member.offline")
        XCTAssertEqual(model.items?.count, 3)
        server.offline = false
        server.failures["GET /notifications"] = (500, "INTERNAL")
        await model.reload()
        XCTAssertEqual(model.failure, "member.failed")
        XCTAssertNil(model.items)
    }

    func testOpeningMarksAsReadAndLeadsToItsScreen() async {
        await model.reload()
        await model.open(model.items![0])
        XCTAssertEqual(model.target, .chat("7d1f3c52-0000-4000-8000-000000000003"))
        XCTAssertEqual(model.items?[0].read, true)
        XCTAssertEqual(unread.value, 1)
        // The screen opens although marking fails, and nothing is said about it.
        server.failures["POST /notifications/read"] = (500, "INTERNAL")
        await model.open(model.items![1])
        XCTAssertEqual(model.target, .inbox(nil))
        XCTAssertNil(model.failure)
        XCTAssertEqual(unread.value, 1)
    }

    func testWhatTheAppHasNoScreenForGoesToTheWebsite() async {
        for path in ["/settings", "/something/new"] {
            server.list["all"] = page(path, read: true)
            await model.reload()
            await model.open(model.items![0])
            XCTAssertNil(model.target)
            XCTAssertEqual(model.notice, "notifications.onWebsite")
            XCTAssertEqual(model.website, path)
        }
        server.list["all"] = page("", read: true)
        await model.reload()
        await model.open(model.items![0])
        XCTAssertEqual(model.notice, "notifications.noScreen")
        XCTAssertNil(model.website)
    }

    func testATapIsLookedUpInTheMembersOwnList() async {
        await model.tapped(first, owner: me)
        XCTAssertEqual(model.target, .chat("7d1f3c52-0000-4000-8000-000000000003"))
        XCTAssertNil(model.notice)
        XCTAssertNotNil(model.items)
        model.target = nil
        // An archived one is found too.
        await model.tapped("7d1f3c52-0000-4000-8000-000000000104", owner: nil)
        XCTAssertNil(model.target)
        XCTAssertNil(model.notice)
        XCTAssertTrue(StubServer.calls.contains { $0.path.contains("filter=archived") })
    }

    func testATapForAnotherAccountOrAGoneNotificationOpensOnlyTheList() async {
        await model.tapped("7d1f3c52-0000-4000-8000-000000000999", owner: me)
        XCTAssertEqual(model.notice, "notifications.gone")
        XCTAssertNil(model.target)
        XCTAssertEqual(model.items?.count, 3)
        StubServer.calls = []
        await model.tapped(first, owner: "did:plc:fictional-other")
        XCTAssertEqual(model.notice, "notifications.otherAccount")
        XCTAssertNil(model.target)
        XCTAssertEqual(StubServer.calls.map(\.path), ["/api/notifications?filter=all&limit=20"])
        XCTAssertTrue(server.changes.isEmpty)
    }

    func testTheCountKeepsItsLastValueWhenItCannotBeRead() async {
        await unread.load(NotificationsAPI(api: api()))
        XCTAssertEqual(StubServer.calls.first?.path, "/api/notifications?filter=unread&limit=1")
        XCTAssertEqual(unread.value, 2)
        server.offline = true
        await unread.load(NotificationsAPI(api: api()))
        XCTAssertEqual(unread.value, 2)
    }

    func testNothingPrivateIsPrinted() async throws {
        await model.reload()
        var dumped = ""
        dump(model.items![0], to: &dumped)
        XCTAssertFalse(dumped.contains("New message"))
        XCTAssertFalse("\(model.items![0])".contains("New message"))
    }

    func testEmailCodes() {
        let code = String(repeating: "aB3_-", count: 8) + "abc"
        XCTAssertEqual(emailToken(" \(code)\n"), code)
        XCTAssertEqual(emailToken("https://patchwork.example/notifications?emailToken=\(code)"), code)
        for text in ["", "short", code + "a", "https://patchwork.example/notifications",
                     "https://patchwork.example/?emailToken=\(code)&emailToken=\(code)"] { XCTAssertNil(emailToken(text), text) }
    }
}

/// Stands in for iOS and Apple. Nothing here asks Apple for anything.
@MainActor
private final class FakePhone: PushPhone {
    var environment: PushEnvironment? = .sandbox
    var allowed = PushPermission.notAsked
    var answer = PushPermission.allowed
    var token: Data? = Data([0x00, 0x11, 0xff])
    var silent = false
    private(set) var log: [String] = []
    weak var push: PushInstallation?

    func permission() async -> PushPermission { allowed }
    func ask() async -> PushPermission {
        log.append("ask")
        allowed = answer
        return answer
    }
    func register() {
        log.append("register")
        if silent { return }
        if let token { push?.received(token) } else { push?.failed() }
    }
    func unregister() { log.append("unregister") }
    func clearShown() { log.append("clear") }
    func forget() { log = [] }
}

@MainActor
final class PushTests: XCTestCase {
    private var server: NotificationServer!
    private var file: MemoryBytes!
    private var phone: FakePhone!
    private var push: PushInstallation!
    private var model: ChannelsModel!
    private let other = "did:plc:fictional-other"

    override func setUp() async throws {
        server = try NotificationServer()
        file = MemoryBytes()
        phone = FakePhone()
        launch()
    }

    /// Starts the app again with what the phone kept.
    private func launch() {
        push = PushInstallation(file: file, phone: phone, patience: .milliseconds(50))
        phone.push = push
        phone.forget()
        push.start()
        model = ChannelsModel(api: NotificationsAPI(api: api()), did: me, push: push)
    }

    private func turnOn() async {
        phone.allowed = .allowed
        await model.turnOn()
        XCTAssertEqual(push.owner, me)
        phone.forget()
        StubServer.calls = []
    }

    private var installations: [StubServer.Call] { server.changes.filter { $0.path == "/api/notifications/installations" } }

    func testTheEntitlementAndTheServerNameTheSameEnvironment() {
        XCTAssertEqual(PushEnvironment(entitlement: "development")?.rawValue, "sandbox")
        XCTAssertEqual(PushEnvironment(entitlement: "production")?.rawValue, "production")
        for word in ["", "sandbox", "Production", "$(PATCHWORK_PUSH_ENVIRONMENT)"] { XCTAssertNil(PushEnvironment(entitlement: word)) }
    }

    func testNothingIsAskedBeforeTheMemberAsks() async {
        await model.reload()
        XCTAssertEqual(model.phone, .off)
        try? await push.register(me, NotificationsAPI(api: api()))
        XCTAssertFalse(phone.log.contains("ask") || phone.log.contains("register"))
        XCTAssertTrue(server.changes.isEmpty)
    }

    func testTurningOnAsksThenRegistersAsTheContractSays() async throws {
        await model.reload()
        await model.turnOn()
        XCTAssertTrue(phone.log.contains("ask"))
        XCTAssertEqual(server.sent, ["PUT /account/preferences", "POST /notifications/installations"])
        let choice = server.changes[0].body["preferences"] as? [String: Any]
        XCTAssertEqual(choice?["notifications"] as? [String: Bool], ["inApp": true, "email": false, "push": true])
        XCTAssertEqual(choice?["language"] as? String, "es")
        let sent = installations[0].body
        let example = try JSONSerialization.jsonObject(with: Data(StubServer.fixture("notification-installation-apns").utf8)) as? [String: Any]
        XCTAssertEqual(Set(sent.keys), Set(example!.keys))
        XCTAssertEqual(sent["platform"] as? String, "apns")
        XCTAssertEqual(sent["environment"] as? String, "sandbox")
        XCTAssertEqual(sent["token"] as? String, "0011ff")
        XCTAssertTrue(AppLinks.isID(sent["installationId"] as? String ?? ""))
        // The fixture's server does not send yet.
        XCTAssertEqual(model.phone, .notSent)
        XCTAssertNil(model.phoneNotice)
        XCTAssertFalse(String(decoding: file.content!, as: UTF8.self).contains("0011ff"))
    }

    func testADeniedPermissionLeadsToTheSettings() async {
        phone.answer = .denied
        await model.reload()
        await model.turnOn()
        XCTAssertEqual(model.phone, .denied)
        XCTAssertNil(push.owner)
        XCTAssertTrue(server.changes.isEmpty)
        phone.allowed = .allowed
        await model.look()
        XCTAssertEqual(model.phone, .off)
    }

    func testPermissionTakenBackLaterIsSaid() async {
        await turnOn()
        phone.allowed = .denied
        await model.look()
        XCTAssertEqual(model.phone, .heldBack)
    }

    func testAFailedRegistrationLeavesItOff() async {
        phone.allowed = .allowed
        phone.token = nil
        await model.turnOn()
        XCTAssertEqual(model.phoneNotice, "notifications.phoneService")
        XCTAssertEqual(model.phone, .off)
        // Apple does not answer at all.
        phone.silent = true
        await model.turnOn()
        XCTAssertEqual(model.phoneNotice, "notifications.phoneService")
        XCTAssertNil(push.owner)
        XCTAssertTrue(installations.isEmpty)
    }

    func testABuildWithoutPushNeverCallsApple() async {
        phone.environment = nil
        launch()
        await model.reload()
        XCTAssertEqual(model.phone, .notInBuild)
        phone.allowed = .allowed
        await model.turnOn()
        push.forget()
        push.sessionRefused()
        XCTAssertNil(push.owner)
        XCTAssertFalse(phone.log.contains { $0 != "ask" })
        XCTAssertTrue(installations.isEmpty)
    }

    func testTurnedOffForTheWholeAccountElsewhere() async {
        await turnOn()
        server.channels = "none"
        await model.reload()
        XCTAssertEqual(model.phone, .offElsewhere)
        XCTAssertNil(push.owner)
        XCTAssertEqual(phone.log, ["unregister", "clear"])
    }

    func testTheServerRefusesAPhoneOfAnAccountThatTurnedPushOff() async {
        await turnOn()
        launch()
        server.failures["POST /notifications/installations"] = (409, "PUSH_OPT_IN_REQUIRED")
        try? await push.register(me, NotificationsAPI(api: api()))
        XCTAssertNil(push.owner)
        XCTAssertEqual(push.offElsewhere, me)
    }

    func testTurningOffRemovesThisPhoneAndLeavesTheAccountsChoice() async {
        await turnOn()
        await model.turnOff()
        XCTAssertEqual(server.sent, ["DELETE /notifications/installations"])
        XCTAssertEqual(phone.log, ["unregister", "clear"])
        XCTAssertEqual(model.phone, .off)
        XCTAssertEqual(model.phoneNotice, "notifications.phoneStopped")
        XCTAssertNil(file.content)
    }

    func testEveryStartRegistersAgainWithTheSameInstallation() async throws {
        phone.allowed = .allowed
        await model.turnOn()
        let first = installations[0].body["installationId"] as? String
        launch()
        XCTAssertTrue(phone.log.isEmpty)
        XCTAssertNil(push.registration)
        phone.token = Data([0xaa])
        try await push.register(me, NotificationsAPI(api: api()))
        XCTAssertEqual(installations.last?.body["installationId"] as? String, first)
        XCTAssertEqual(installations.last?.body["token"] as? String, "aa")
        // Another member who signs in did not turn it on.
        let count = installations.count
        try await push.register(other, NotificationsAPI(api: api()))
        XCTAssertEqual(installations.count, count)
    }

    func testANewTokenAsksForANewRegistration() async {
        await turnOn()
        push.received(Data([0x00, 0x11, 0xff]))
        XCTAssertEqual(push.renewals, 0)
        push.received(Data([0xbb]))
        XCTAssertEqual(push.renewals, 1)
        push.forget()
        phone.forget()
        push.received(Data([0xcc]))
        XCTAssertEqual(push.renewals, 1)
        XCTAssertEqual(phone.log, ["unregister", "clear"])
    }

    func testATokenOfAnotherAccountIsReplacedOnce() async {
        phone.allowed = .allowed
        server.failures["POST /notifications/installations"] = (409, "INSTALLATION_OWNERSHIP_CONFLICT")
        await model.turnOn()
        XCTAssertEqual(installations.count, 2)
        XCTAssertEqual(model.phoneNotice, "notifications.phoneTaken")
        XCTAssertNil(push.owner)
    }

    func testAnotherAccountTakesOverThePhoneWithTheSameInstallation() async {
        phone.allowed = .allowed
        await model.turnOn()
        let first = installations[0].body["installationId"] as? String
        // The last member left without a connection, so the server still has the phone.
        server.offline = true
        let last = push.farewell()
        push.forget()
        await last?(api())
        XCTAssertNil(push.owner)
        server.offline = false
        push.keepOnly(other)
        let next = ChannelsModel(api: NotificationsAPI(api: api()), did: other, push: push)
        await next.turnOn()
        XCTAssertEqual(push.owner, other)
        XCTAssertEqual(installations.last?.body["installationId"] as? String, first)
    }

    func testAnotherPersonsSignInStopsThePhone() async {
        await turnOn()
        push.keepOnly(me)
        XCTAssertTrue(push.listening)
        push.keepOnly(other)
        XCTAssertNil(push.owner)
        XCTAssertEqual(phone.log, ["unregister", "clear"])
    }

    func testARefusedSessionStopsUntilTheSameMemberIsBack() async throws {
        await turnOn()
        push.sessionRefused()
        XCTAssertEqual(phone.log, ["unregister", "clear"])
        XCTAssertFalse(push.listening || push.arrived())
        // iOS is told again at every start.
        launch()
        XCTAssertEqual(phone.log, ["unregister", "clear"])
        push.keepOnly(me)
        try await push.register(me, NotificationsAPI(api: api()))
        XCTAssertTrue(push.listening && push.arrived())
        XCTAssertEqual(push.arrivals, 1)
    }

    func testAPhoneThatCannotSaveKeepsNoOwner() async {
        file.locked = true
        phone.allowed = .allowed
        await model.turnOn()
        XCTAssertNil(push.owner)
        XCTAssertEqual(model.phoneNotice, "notifications.phoneService")
        file.locked = false
        await turnOn()
        file.locked = true
        push.forget()
        XCTAssertNil(push.owner)
        XCTAssertEqual(phone.log, ["unregister", "clear"])
        XCTAssertNil(file.content)
    }

    func testAnUnreadableRecordHasNoOwner() async {
        file.content = Data("damaged".utf8)
        launch()
        XCTAssertNil(push.owner)
        XCTAssertEqual(phone.log, ["unregister", "clear"])
    }

    func testEmailIsConfirmedAndTurnedOnWithoutTouchingThePhone() async {
        await model.reload()
        model.email = "  member@example.org "
        await model.addEmail()
        XCTAssertEqual(server.changes[0].body["email"] as? String, "member@example.org")
        XCTAssertEqual(model.emailNotice, "notifications.emailSent")
        XCTAssertEqual(model.email, "")
        model.code = "not a code"
        let before = server.changes.count
        await model.confirmEmail()
        XCTAssertEqual(model.emailNotice, "notifications.codeInvalid")
        XCTAssertEqual(server.changes.count, before)
        model.code = "https://patchwork.example/notifications?emailToken=" + String(repeating: "a", count: 43)
        await model.confirmEmail()
        XCTAssertEqual(model.emailNotice, "notifications.emailConfirmed")
        await model.removeEmail()
        XCTAssertEqual(model.emailNotice, "notifications.emailRemoved")
        XCTAssertTrue(installations.isEmpty)
    }

    func testEveryRefusalOfTheContractHasASentence() async throws {
        struct Refusal: Decodable { let status: Int, code: String }
        let refusals = try JSONDecoder().decode([String: Refusal].self, from: Data(StubServer.fixture("notification-refusals").utf8))
        for (name, refusal) in refusals where !["notFound", "pushOff"].contains(name) {
            server.failures["POST /notifications/email"] = (refusal.status, refusal.code)
            model.email = "member@example.org"
            await model.addEmail()
            XCTAssertNotEqual(model.emailNotice, "member.failed", name)
            XCTAssertNotNil(model.emailNotice, name)
            // What was typed stays for another try.
            XCTAssertEqual(model.email, "member@example.org")
        }
    }
}
