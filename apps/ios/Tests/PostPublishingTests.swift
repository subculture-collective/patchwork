import XCTest
@testable import PatchworkCore

private let owner = "did:plc:alice"
private let postURI = "at://did:plc:alice/app.patchwork.aid.post/3abc"
private let geographyDirectory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages/at-lexicons/src")

private func geography() throws -> PublicGeography { try PublicGeography(directory: geographyDirectory) }

/// What the form keeps and never publishes.
private let secrets = ["FICTIONAL-TAG-7421", "2026-12-24T09:00", "2026-12-24T11:30"]

private func written(_ title: String = "Fictional soup") -> PostingDraft {
    var draft = PostingDraft(title: title, details: "Fictional neighbors need soup.", postalCode: "60601")
    draft.tagsText = secrets[0]
    draft.startAt = secrets[1]
    draft.endAt = secrets[2]
    return draft
}

@MainActor
private func stubbedPosts() -> PostsAPI {
    PostsAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}), did: owner)
}

private func json(_ text: String) throws -> NSDictionary {
    try XCTUnwrap(JSONSerialization.jsonObject(with: Data(text.utf8)) as? NSDictionary)
}

private func refusal(_ status: Int, _ code: String) -> (Int, String) {
    (status, #"{"error":{"code":"\#(code)","message":"fictional"}}"#)
}

/// The server's answer to a publication, from the fixture that its tests check.
private func confirmation() throws -> (Int, String) { (201, try StubServer.fixture("authoring-post")) }

final class PostRecordTests: XCTestCase {
    private func record(_ draft: PostingDraft) throws -> NSDictionary {
        let post = try XCTUnwrap(draft.post(in: try geography().postalArea(draft.postalCode)))
        return try json(String(decoding: JSONEncoder().encode(post.record(at: "2026-07-10T12:00:00.123Z")), as: UTF8.self))
    }

    private func fixture(_ name: String) throws -> NSDictionary {
        try XCTUnwrap(json(StubServer.fixture("post-requests"))[name] as? NSDictionary)
    }

    func testSendsTheRecordsThatTheServerChecks() throws {
        XCTAssertEqual(try record(written()), try fixture("createWithZip"))

        var offer = PostingDraft(kind: .offer, title: " Fictional crib ", details: "A fictional spare crib.\n",
                                 postalCode: "10111", category: .childcare)
        offer.countyInstead = true
        XCTAssertEqual(try record(offer), try fixture("createOfferWithCounty"))
    }

    func testTheSameContentHasTheSameDigestWhateverStaysOnThePhone() throws {
        let area = try geography().postalArea("60601")
        var other = written()
        other.tagsText = ""
        other.startAt = ""
        other.title = "  Fictional soup  "
        XCTAssertEqual(written().post(in: area)?.digest, other.post(in: area)?.digest)
        XCTAssertNotEqual(written().post(in: area)?.digest, written("Fictional bread").post(in: area)?.digest)
        XCTAssertNil(written(" \u{FEFF} ").post(in: area))
        XCTAssertNil(written().post(in: nil))
    }

    func testAListingFillsInItsNameCategoryAndSearchedZip() {
        let draft = PostingDraft.asking(title: "I need help accessing Fictional Kitchen.", category: "food-bank",
                                        searchedZip: "60601")
        XCTAssertEqual(draft, PostingDraft(title: "I need help accessing Fictional Kitchen.", postalCode: "60601"))
        let categories = ["shelter", "clinic", "library", "future"].map {
            PostingDraft.asking(title: "", category: $0, searchedZip: "6060").category
        }
        XCTAssertEqual(categories, [.shelter, .medical, .other, .other])
        XCTAssertEqual(PostingDraft.asking(title: "", category: "", searchedZip: "6060").postalCode, "")
    }
}

@MainActor
final class PublishingTests: XCTestCase {
    private let file = MemoryBytes()
    private var drafts: PostDraftStore!

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { _ in throw URLError(.notConnectedToInternet) }
        drafts = PostDraftStore(file: file)
        drafts.keepOnly(owner)
    }

    private func opened(starting: PostingDraft? = nil) async -> PostComposer {
        let composer = PostComposer(did: owner, posts: stubbedPosts(), drafts: drafts, geography: geography,
                                    starting: starting, pause: {})
        await composer.open()
        return composer
    }

    private func type(_ draft: PostingDraft, in composer: PostComposer) {
        composer.draft = draft
        composer.changed()
    }

    private func publish(_ composer: PostComposer) async {
        composer.publish()
        await composer.publication?.value
    }

    private var keys: [String?] { StubServer.calls.map { $0.headers["Idempotency-Key"] } }

    func testSendsOnlyWhenPublishIsPressedAndOnlyThePublicFields() async throws {
        let composer = await opened()
        type(written(), in: composer)
        composer.save()
        composer.check()
        composer.resume()
        XCTAssertTrue(StubServer.calls.isEmpty)

        StubServer.answer = { _ in try confirmation() }
        await publish(composer)

        let call = try XCTUnwrap(StubServer.calls.first)
        XCTAssertEqual(StubServer.calls.count, 1)
        XCTAssertEqual([call.method, call.path], ["POST", "/api/at/aid-posts"])
        XCTAssertEqual(Set(call.body.keys), ["$type", "version", "title", "description", "category", "urgency", "status",
                                             "location", "createdAt", "updatedAt"])
        XCTAssertEqual(call.body["location"] as? [String: String], ["countryCode": "US", "postalCode": "60601"])
        let sent = String(decoding: try JSONSerialization.data(withJSONObject: call.body), as: UTF8.self)
        for secret in secrets { XCTAssertFalse(sent.contains(secret), secret) }
        XCTAssertTrue(composer.published)
        XCTAssertEqual(composer.draft, PostingDraft())
        XCTAssertNil(file.content)
    }

    func testALostAnswerKeepsTheKeyAndChangedTextGetsANewOne() async throws {
        let first = await opened()
        type(written(), in: first)
        StubServer.answer = { _ in throw URLError(.timedOut) }
        await publish(first)
        XCTAssertTrue(first.unconfirmed)
        XCTAssertFalse(first.published)
        XCTAssertNil(first.refusal)

        // After a restart the same content repeats the key and the time.
        let second = await opened()
        XCTAssertTrue(second.unconfirmed)
        XCTAssertEqual(StubServer.calls.count, 1, "nothing is sent by itself")
        await publish(second)
        XCTAssertEqual(keys[0], keys[1])
        XCTAssertEqual(StubServer.calls[0].body as NSDictionary, StubServer.calls[1].body as NSDictionary)

        type(written("Fictional bread"), in: second)
        StubServer.answer = { _ in try confirmation() }
        await publish(second)
        XCTAssertNotEqual(keys[2], keys[1])
        XCTAssertTrue(second.published)
        XCTAssertNil(file.content)
    }

    func testARefusalKeepsTheDraftAndSaysWhy() async {
        let composer = await opened()
        type(written(), in: composer)
        let answers: [(Int, String, PostRefusal?)] = [
            (422, "SENSITIVE_DATA_REVIEW", .privateDetails),
            (422, "EMERGENCY_INTENT_REVIEW", .emergency),
            (503, "SUBMISSION_SAFETY_UNAVAILABLE", .safetyUnavailable),
            (400, "INVALID_RECORD", .invalid),
        ]
        for (status, code, expected) in answers {
            StubServer.answer = { _ in refusal(status, code) }
            await publish(composer)
            XCTAssertEqual(composer.refusal, expected, code)
            XCTAssertFalse(composer.unconfirmed, code)
            XCTAssertFalse(composer.published, code)
            XCTAssertEqual(drafts.load(owner), .found(written()), code)
        }
        // The provider may have the record although the server says it is unavailable.
        StubServer.answer = { _ in refusal(503, "PDS_UNAVAILABLE") }
        await publish(composer)
        XCTAssertTrue(composer.unconfirmed)
        XCTAssertNil(composer.refusal)
    }

    func testOnlyTheSafetyReviewSettlesATryThatHadNoAnswer() async {
        let composer = await opened()
        type(written(), in: composer)
        await publish(composer)
        StubServer.answer = { _ in refusal(503, "MAINTENANCE_MODE_ACTIVE") }
        await publish(composer)
        XCTAssertTrue(composer.unconfirmed)
        XCTAssertEqual(composer.refusal, .other("MAINTENANCE_MODE_ACTIVE"))

        // A new text that is refused leaves the older try as open as it was.
        type(written("Fictional bread"), in: composer)
        StubServer.answer = { _ in refusal(422, "SENSITIVE_DATA_REVIEW") }
        await publish(composer)
        XCTAssertTrue(composer.unconfirmed)

        type(written(), in: composer)
        await publish(composer)
        XCTAssertEqual(keys.last, keys.first)
        XCTAssertFalse(composer.unconfirmed)
    }

    func testAnAnswerAboutSomeoneElsesPostConfirmsNothing() async {
        let composer = await opened()
        type(written(), in: composer)
        StubServer.answer = { _ in
            let (status, body) = try confirmation()
            return (status, body.replacingOccurrences(of: owner, with: "did:plc:bob"))
        }
        await publish(composer)
        XCTAssertFalse(composer.published)
        XCTAssertTrue(composer.unconfirmed)
        XCTAssertNotNil(file.content)
    }

    func testNothingIsSentWhenItemsAreMissingOrTheKeyCannotBeSaved() async {
        let composer = await opened()
        await publish(composer)
        XCTAssertEqual(composer.issues, [.title, .details, .location])

        type(written(), in: composer)
        file.locked = true
        await publish(composer)
        XCTAssertEqual(composer.refusal, .unsaved)
        XCTAssertFalse(composer.unconfirmed)
        XCTAssertTrue(StubServer.calls.isEmpty)
    }

    func testAPostFromAListingDoesNotReplaceADraftWithoutAsking() async {
        let asked = PostingDraft.asking(title: "Fictional ask", category: "clinic", searchedZip: "00000")
        var usable = asked
        usable.postalCode = ""

        // An empty form takes it, without a ZIP that has no area.
        let empty = await opened(starting: asked)
        XCTAssertNil(empty.offered)
        XCTAssertEqual(empty.draft, usable)
        XCTAssertEqual(drafts.load(owner), .found(usable))

        XCTAssertTrue(drafts.save(written(), for: owner))
        let kept = await opened(starting: asked)
        XCTAssertEqual(kept.offered, usable)
        XCTAssertEqual(kept.draft, written())
        await publish(kept)
        XCTAssertTrue(StubServer.calls.isEmpty, "the choice comes first")
        kept.answerOffered(replace: false)
        XCTAssertEqual(drafts.load(owner), .found(written()))

        let replaced = await opened(starting: asked)
        replaced.answerOffered(replace: true)
        XCTAssertEqual(replaced.draft, usable)
        XCTAssertEqual(drafts.load(owner), .found(usable))
    }

    func testAnotherScreensPublicationLeavesThisOne() async {
        let waiting = await opened()
        type(written(), in: waiting)
        waiting.save()
        let other = await opened()
        StubServer.answer = { _ in try confirmation() }
        await publish(other)
        waiting.resume()
        XCTAssertEqual(waiting.draft, PostingDraft())
    }
}

@MainActor
final class MyPostsTests: XCTestCase {
    /// What the stub server answers to each change. Reads come from the shared fixtures.
    private var change: (Int, String) = (200, "{}")
    private var listed = true
    private var post = ""
    private var lifecycle = ""

    override func setUp() async throws {
        StubServer.calls = []
        post = try StubServer.fixture("authoring-post")
        lifecycle = try StubServer.fixture("post-lifecycle")
        let list = try StubServer.fixture("publication-projected")
            .replacingOccurrences(of: "at://did:plc:receiptowner/app.patchwork.aid.post/request", with: postURI)
        let none = #"{"page":1,"pageSize":20,"total":0,"hasNextPage":false,"requests":[]}"#
        StubServer.answer = { @MainActor [unowned self] call in
            if call.method != "GET" { return change }
            if call.path.hasPrefix("/api/account/requests") { return (200, listed ? list : none) }
            if call.path.hasPrefix("/api/at/aid-posts?") { return (200, post) }
            return (200, lifecycle)
        }
    }

    private func opened() async throws -> MyPosts {
        let model = MyPosts(posts: stubbedPosts(), geography: geography)
        model.reload()
        await model.working?.value
        model.show(try XCTUnwrap(model.list?.requests.first))
        await model.working?.value
        return model
    }

    private var changes: [StubServer.Call] { StubServer.calls.filter { $0.method != "GET" } }

    private func editTitle(_ model: MyPosts, _ title: String) async throws {
        model.startEdit()
        await model.working?.value
        var draft = try XCTUnwrap(model.edit?.draft)
        draft.title = title
        model.change(draft)
        model.saveEdit()
        await model.working?.value
    }

    func testReadsTheListAndOnePost() async throws {
        let model = try await opened()
        XCTAssertEqual(model.open?.post?.record.title, "Meal delivery")
        XCTAssertEqual(model.open?.post?.area, "Cook County, Illinois")
        XCTAssertEqual(model.open?.lifecycle?.next, ["open", "resolved"])
        XCTAssertNil(model.loadFailure)
        XCTAssertEqual(StubServer.calls.first?.path, "/api/account/requests?page=1")
    }

    func testAnEditKeepsTheCountyAndNamesTheVersionItChanges() async throws {
        let model = try await opened()
        change = (200, post)
        try await editTitle(model, "Fictional change")
        XCTAssertEqual(model.notice, .saved)
        XCTAssertNil(model.edit)
        let body = try XCTUnwrap(changes.first?.body)
        XCTAssertEqual(changes.first?.method, "PUT")
        XCTAssertEqual(body["expectedCid"] as? String, "bafy-created")
        let record = try XCTUnwrap(body["record"] as? [String: Any])
        XCTAssertEqual(record["title"] as? String, "Fictional change")
        XCTAssertEqual(record["createdAt"] as? String, "2026-07-10T12:00:00.000Z")
        XCTAssertEqual(record["location"] as? [String: String], ["countryCode": "US", "countyId": "17031"])
    }

    func testARefusedOrUnansweredEditIsNeverReportedAsSaved() async throws {
        let model = try await opened()
        change = refusal(422, "SENSITIVE_DATA_REVIEW")
        try await editTitle(model, "Fictional change")
        XCTAssertNil(model.notice)
        XCTAssertEqual(model.edit?.refusal, .privateDetails)
        XCTAssertEqual(model.edit?.draft.title, "Fictional change")

        // No answer: the form stays, and the same press repeats the same change.
        change = refusal(503, "PDS_UNAVAILABLE")
        model.saveEdit()
        await model.working?.value
        model.saveEdit()
        await model.working?.value
        XCTAssertEqual(model.notice, .unconfirmed)
        XCTAssertNotNil(model.edit)
        let sent = Array(changes.suffix(2))
        XCTAssertEqual(sent[0].headers["Idempotency-Key"], sent[1].headers["Idempotency-Key"])
        XCTAssertEqual(sent[0].body as NSDictionary, sent[1].body as NSDictionary)

        change = refusal(400, "REVISION_CONFLICT")
        model.saveEdit()
        await model.working?.value
        XCTAssertEqual(model.notice, .changedElsewhere)
        XCTAssertNil(model.edit)
        XCTAssertEqual(StubServer.calls.last?.method, "GET", "the post is read again")
    }

    func testRefusedChangesSayWhatStoodInTheWay() async throws {
        let model = try await opened()
        let answers: [(Int, String, MyPosts.Notice)] = [
            (403, "UNAUTHORIZED", .forbidden), (404, "NOT_FOUND", .changedElsewhere),
            (409, "PICKUP_HAS_ACTIVE_HELPERS", .activeHelpers), (403, "ROLE_NOT_PERMITTED", .cannotClose),
        ]
        for (status, code, expected) in answers {
            change = refusal(status, code)
            model.close()
            await model.working?.value
            XCTAssertEqual(model.notice, expected, code)
            model.delete()
            await model.working?.value
            XCTAssertEqual(model.notice, expected, code)
            XCTAssertNotNil(model.open, code)
        }
    }

    func testClosingAlsoUpdatesThePublicCopy() async throws {
        let model = try await opened()
        model.close()
        await model.working?.value
        XCTAssertEqual(changes.map(\.path), ["/api/aid/post/transition", "/api/at/aid-posts/status/reconcile"])
        XCTAssertEqual(changes[0].body["targetStatus"] as? String, "resolved")
        XCTAssertEqual(changes[1].body["expectedCid"] as? String, "bafy-created")
        XCTAssertEqual(model.notice, .closed)
    }

    func testDeletingLeavesThePost() async throws {
        let model = try await opened()
        change = (204, "")
        listed = false
        model.delete()
        await model.working?.value
        XCTAssertEqual(changes.first?.method, "DELETE")
        XCTAssertEqual(changes.first?.body as? [String: String], ["uri": postURI, "expectedCid": "bafy-created"])
        XCTAssertEqual(model.notice, .deleted)
        XCTAssertNil(model.open)
        XCTAssertEqual(model.list?.requests.count, 0)
    }

    func testAPostThatIsGoneIsSaidToBeGone() async throws {
        let model = try await opened()
        listed = false
        model.reload()
        await model.working?.value
        XCTAssertEqual(model.notice, .gone)
        XCTAssertNil(model.open)
    }

    func testNothingCanBeChangedWithoutAnAnswerOrWithUnknownValues() async throws {
        let model = try await opened()
        StubServer.answer = { _ in throw URLError(.notConnectedToInternet) }
        model.reload()
        await model.working?.value
        XCTAssertEqual(model.loadFailure, "OFFLINE")
        XCTAssertNil(model.open?.post)
        model.delete()
        model.close()
        await model.working?.value
        XCTAssertTrue(changes.isEmpty)

        let stored = try XCTUnwrap(json(post)["record"] as? [String: Any])
        let data = try JSONSerialization.data(withJSONObject: stored.merging(["category": "future"]) { $1 })
        let unknown = try JSONDecoder().decode(AidPostRecord.self, from: data)
        XCTAssertNil(OwnPost(uri: postURI, cid: "bafy", record: unknown).draft)
    }
}
