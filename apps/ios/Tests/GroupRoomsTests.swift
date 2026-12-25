import XCTest
@testable import PatchworkCore

/// Creating groups and rooms, and closing them.
@MainActor
final class GroupRoomsTests: XCTestCase {
    /// What the server answers, by method and path. A request without an answer fails as offline.
    private var answers: [String: (Int, String)] = [:]

    private let pantryID = "22222222-2222-4222-8222-222222222222"
    private let roomID = "55555555-5555-4555-8555-555555555555"
    private let ride = "at://did:plc:bob/app.patchwork.aid.post/fictional-ride"

    override func setUp() async throws {
        StubServer.calls = []
        answers = [
            "GET /api/groups": (200, try StubServer.fixture("group-admin-mine")),
            "GET /api/groups/join-requests": (200, #"{"requests":[]}"#),
            "GET /api/groups/linkable-requests": (200, try StubServer.fixture("group-linkable-requests")),
            "GET /api/identity/handles": (200, try StubServer.fixture("identity-handles"))
        ]
        StubServer.answer = { call in
            guard let answer = self.answers[self.route(call)] else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    private func api() -> GroupsAPI {
        GroupsAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}), did: "did:plc:alice")
    }

    private func openGroup() async -> GroupAdminModel {
        let model = GroupAdminModel(api: api(), groupID: pantryID, pause: .zero)
        await model.reload()
        return model
    }

    private func groups() async -> GroupsModel {
        let model = GroupsModel(api: api())
        await model.reload()
        return model
    }

    /// The method and path, without the query.
    private func route(_ call: StubServer.Call) -> String {
        "\(call.method) \(call.path.components(separatedBy: "?")[0])"
    }

    private func posts() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }

    private func keys() -> [String] { posts().compactMap { $0.headers["Idempotency-Key"] } }

    private func mine(_ old: String, _ new: String) throws -> (Int, String) {
        (200, try StubServer.fixture("group-admin-mine").replacingOccurrences(of: old, with: new))
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        struct Refusal: Decodable { let status: Int; let code: String }
        let all = try JSONDecoder().decode([String: Refusal].self,
                                           from: Data(try StubServer.fixture("group-admin-refusals").utf8))
        let refusal = try XCTUnwrap(all[name])
        return (refusal.status, #"{"error":{"code":"\#(refusal.code)","message":"Fictional"}}"#)
    }

    func testReadsTheRoomsTheServerAnswersWith() async throws {
        let model = await openGroup()
        XCTAssertEqual(model.data?.group.rooms,
                       [GroupRoom(id: roomID, name: "General", status: "active", linkedRequestUri: nil)])
        answers["GET /api/groups"] = try mine(#""linkedRequestUri": null"#, #""linkedRequestUri": "\#(ride)""#)
        await model.reload()
        XCTAssertEqual(model.data?.group.rooms.first?.linkedRequestUri, ride)
    }

    func testOnlyAnOwnersActiveGroupCanBeClosed() {
        let cases = [("owner", "active", true), ("moderator", "active", false), ("member", "active", false),
                     ("steward", "active", false), ("owner", "closed", false)]
        for (role, status, expected) in cases {
            let group = MemberGroup(id: "1", name: "Fictional", description: "", purpose: "Test",
                                    status: status, actorRole: role)
            XCTAssertEqual(group.canClose, expected, "\(role) \(status)")
        }
    }

    func testANewGroupIsPrivateUnlessChosenAndLinksOnlyAListedRequest() async throws {
        answers["POST /api/groups"] = (201, "{}")
        let model = await groups()
        await model.startGroup()
        guard case .listed(let requests) = model.linkable else { return XCTFail("\(model.linkable)") }
        XCTAssertEqual(requests.map(\.role), ["requester", "helper"])
        XCTAssertEqual(requests.map(\.title), ["Fictional grocery run", nil])

        model.newGroup?.name = "  Fictional seed swap "
        await model.createGroup()
        XCTAssertEqual(posts().count, 0, "A purpose is required")
        model.newGroup?.purpose = "Share seeds."
        await model.createGroup()
        XCTAssertEqual(posts().last?.path, "/api/groups")
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["name": "Fictional seed swap", "description": "", "purpose": "Share seeds.",
                        "visibility": "private"])
        XCTAssertNil(model.newGroup)
        XCTAssertEqual(model.notice?.message, "groups.created")

        await model.startGroup()
        model.newGroup = GroupForm(name: "Fictional rides", purpose: "Share rides.", visibility: "public", link: ride)
        await model.createGroup()
        XCTAssertEqual(posts().last?.body["linkedRequestUri"] as? String, ride)
        XCTAssertEqual(posts().last?.body["visibility"] as? String, "public")
    }

    func testTheFormsKeepTheServersLimits() {
        var group = GroupForm()
        // Each of these is two UTF-16 units, and is not cut in two.
        group.name = String(repeating: "🌱", count: 41)
        XCTAssertEqual(group.name, String(repeating: "🌱", count: 40))
        group.description = String(repeating: "d", count: 1001)
        group.purpose = String(repeating: "p", count: 301)
        XCTAssertEqual([group.description.count, group.purpose.count], [1000, 300])
        XCTAssertTrue(group.complete)
        var room = RoomForm(name: " ")
        XCTAssertFalse(room.complete)
        room.name = String(repeating: "r", count: 81)
        XCTAssertEqual(room.name.count, 80)
    }

    func testAListThatFailsCanBeAskedForAgainAndAChoiceThatIsGoneIsDropped() async throws {
        answers["GET /api/groups/linkable-requests"] = nil
        let model = await openGroup()
        await model.startRoom()
        XCTAssertEqual(model.linkable, .failed)

        answers["GET /api/groups/linkable-requests"] = (200, try StubServer.fixture("group-linkable-requests"))
        await model.loadLinkable()
        XCTAssertTrue(model.linkable.offers(ride))
        model.newRoom?.link = ride

        // A later failure keeps what was listed.
        answers["GET /api/groups/linkable-requests"] = nil
        await model.loadLinkable()
        XCTAssertEqual(model.newRoom?.link, ride)

        answers["GET /api/groups/linkable-requests"] = (200, #"{"requests":[]}"#)
        await model.loadLinkable()
        XCTAssertEqual(model.newRoom?.link, "")
    }

    func testAModeratorMakesARoomAndARetryKeepsItsKey() async throws {
        answers["GET /api/groups"] = try mine(#""actorRole": "owner""#, #""actorRole": "moderator""#)
        let model = await openGroup()
        await model.startRoom()
        model.newRoom = RoomForm(name: " Fictional planning ", link: ride)
        await model.createRoom()
        XCTAssertEqual(model.notice?.message, "member.offline")
        XCTAssertNotNil(model.newRoom, "What was typed stays")

        answers["POST /api/groups/rooms"] = (201, "{}")
        await model.createRoom()
        XCTAssertEqual(posts().last?.body as? [String: String],
                       ["groupId": pantryID, "name": "Fictional planning", "linkedRequestUri": ride])
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(Set(keys()).count, 1)
        XCTAssertNil(model.newRoom)
        XCTAssertEqual(model.notice?.message, "groups.updated")
    }

    func testAMemberCannotStartAChangeToRooms() async throws {
        answers["GET /api/groups"] = try mine(#""actorRole": "owner""#, #""actorRole": "member""#)
        let model = await openGroup()
        model.newRoom = RoomForm(name: "Fictional planning")
        await model.createRoom()
        await model.closeRoom(try XCTUnwrap(model.data?.group.rooms.first))
        let list = await groups()
        await list.close(try XCTUnwrap(list.data?.groups.first))
        XCTAssertEqual(posts().count, 0)
    }

    func testAClosedRoomIsReadAsClosedAndNotClosedAgain() async throws {
        answers["POST /api/groups/room-closures"] = (200, "{}")
        let model = await openGroup()
        let room = try XCTUnwrap(model.data?.group.rooms.first)
        // Only the room's own status, which comes after its link.
        answers["GET /api/groups"] = try mine(
            "\"linkedRequestUri\": null,\n          \"status\": \"active\"",
            "\"linkedRequestUri\": null,\n          \"status\": \"closed\"")
        await model.closeRoom(room)
        XCTAssertEqual(posts().last?.body as? [String: String], ["groupId": pantryID, "roomId": roomID])
        XCTAssertEqual(model.data?.group.rooms.map(\.status), ["closed"])
        await model.closeRoom(room)
        XCTAssertEqual(posts().count, 1)
    }

    func testARefusedRoomChangeSaysWhyAndReadsAgain() async throws {
        let cases = [
            ("memberCreatesRoom", "rooms", "groups.moderatorRequired"),
            ("memberNotAuthorizedForRequest", "rooms", "groups.roomLinkRefused"),
            ("invalidRoom", "rooms", "groups.roomInvalid"),
            ("roomInClosedGroup", "rooms", "groups.unavailable"),
            ("memberClosesRoom", "room-closures", "groups.moderatorRequired"),
            ("removedModeratorClosesRoom", "room-closures", "groups.unavailable"),
            ("roomAlreadyClosed", "room-closures", "groups.roomGone")
        ]
        for (name, path, message) in cases {
            StubServer.calls = []
            answers["POST /api/groups/\(path)"] = try refusal(name)
            let model = await openGroup()
            if path == "rooms" {
                await model.startRoom()
                model.newRoom?.name = "Fictional planning"
                await model.createRoom()
            } else {
                await model.closeRoom(try XCTUnwrap(model.data?.group.rooms.first))
            }
            XCTAssertEqual(model.notice?.message, message, name)
            XCTAssertTrue(StubServer.calls.drop { $0.method != "POST" }.map(route).contains("GET /api/groups"), name)
        }
    }

    func testAGroupThatIsGoneLeavesNoRoomBehind() async throws {
        let model = await openGroup()
        await model.startRoom()
        answers["GET /api/groups"] = (200, #"{"groups":[],"invitations":[],"outgoingInvitations":[]}"#)
        await model.reload()
        XCTAssertNil(model.data)
        XCTAssertNil(model.newRoom)
        XCTAssertEqual(model.notice?.message, "groups.unavailable")

        // The same goes for a group that the server now answers as closed.
        answers["GET /api/groups"] = try mine(#""status": "active","#, #""status": "closed","#)
        await model.reload()
        XCTAssertNil(model.data)
    }

    func testAnOwnerClosesAGroup() async throws {
        answers["POST /api/groups/closures"] = (200, "{}")
        let model = await groups()
        let group = try XCTUnwrap(model.data?.groups.first)
        answers["GET /api/groups"] = try mine(#""status": "active","#, #""status": "closed","#)
        await model.close(group)
        XCTAssertEqual(posts().last?.path, "/api/groups/closures")
        XCTAssertEqual(posts().last?.body as? [String: String], ["groupId": pantryID])
        XCTAssertEqual(model.data?.groups.first?.status, "closed")
        XCTAssertEqual(model.notice, GroupsNotice(area: .closeGroup))
        await model.close(group)
        XCTAssertEqual(posts().count, 1)
    }

    func testAnOwnerWhoIsNoLongerOneCannotCloseAGroup() async throws {
        for (name, message) in [("moderatorClosesGroup", "groups.ownerRequired"),
                                ("closedGroupClosedAgain", "groups.unavailable")] {
            answers["GET /api/groups"] = (200, try StubServer.fixture("group-admin-mine"))
            answers["POST /api/groups/closures"] = try refusal(name)
            let model = await groups()
            let group = try XCTUnwrap(model.data?.groups.first)
            answers["GET /api/groups"] = try mine(#""actorRole": "owner""#, #""actorRole": "moderator""#)
            await model.close(group)
            XCTAssertEqual(model.notice?.message, message, name)
            XCTAssertEqual(model.data?.groups.first?.canClose, false, name)
        }
    }

    func testARefusedNewGroupSaysWhyAndKeepsWhatWasTyped() async throws {
        for (name, message) in [("invalidGroup", "groups.invalid"),
                                ("groupLinkedToHiddenRequest", "groups.linkRefused")] {
            answers["POST /api/groups"] = try refusal(name)
            answers["GET /api/groups/linkable-requests"] = (200, try StubServer.fixture("group-linkable-requests"))
            let model = await groups()
            await model.startGroup()
            model.newGroup = GroupForm(name: "Fictional seed swap", purpose: "Share seeds.", link: ride)
            answers["GET /api/groups/linkable-requests"] = (200, #"{"requests":[]}"#)
            await model.createGroup()
            XCTAssertEqual(model.notice?.message, message, name)
            XCTAssertEqual(model.newGroup?.name, "Fictional seed swap", name)
            // Only a refused link asks for the list again.
            XCTAssertEqual(model.newGroup?.link, name == "invalidGroup" ? ride : "", name)
        }
    }

    func testAClosingWithoutAnAnswerIsNotReportedAsDone() async throws {
        let model = await openGroup()
        let room = try XCTUnwrap(model.data?.group.rooms.first)
        await model.closeRoom(room)
        XCTAssertEqual(model.notice?.message, "groups.closeUnconfirmed")
        XCTAssertNotNil(model.data)
        answers["POST /api/groups/room-closures"] = (200, "{}")
        await model.closeRoom(room)
        XCTAssertEqual(keys().count, 2)
        XCTAssertEqual(Set(keys()).count, 1)

        let list = await groups()
        await list.close(try XCTUnwrap(list.data?.groups.first))
        XCTAssertEqual(list.notice?.message, "groups.closeUnconfirmed")
    }
}
