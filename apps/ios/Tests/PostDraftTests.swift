import XCTest
@testable import PatchworkCore

/// Stands in for the protected file. `locked` refuses to read and write, as a locked phone does.
final class MemoryBytes: ProtectedBytes {
    struct Refused: Error {}
    var content: Data?
    var writes = 0
    var locked = false
    var keepsFiles = false

    func read() throws -> Data? {
        if locked, content != nil { throw Refused() }
        return content
    }
    func write(_ content: Data) throws {
        if locked { throw Refused() }
        writes += 1
        self.content = content
    }
    func delete() throws {
        if keepsFiles { throw Refused() }
        content = nil
    }
}

private let one = "did:plc:fictional-one"
private let two = "did:plc:fictional-two"
private let canary = "FICTIONAL-CANARY-7421"
private let geographyDirectory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages/at-lexicons/src")

private func fictional(_ title: String = "Fictional soup") -> PostingDraft {
    var draft = PostingDraft()
    draft.title = title
    draft.details = "Fictional neighbors need soup. \(canary)"
    draft.postalCode = "60601"
    draft.tagsText = "Step-free"
    draft.startAt = "2026-12-24T09:00"
    draft.endAt = "2026-12-24T11:30"
    return draft
}

final class PostingDraftTests: XCTestCase {
    private func issues(_ draft: PostingDraft, zone: TimeZone = .gmt) throws -> [PostingIssue] {
        let area = try PublicGeography(directory: geographyDirectory).postalArea(draft.postalCode)
        return draft.issues(area: area, zone: zone)
    }

    func testSavesOnlyTheListedFields() throws {
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(fictional())) as? [String: Any])
        XCTAssertEqual(Set(json.keys), ["kind", "title", "details", "postalCode", "countyInstead", "category", "urgency",
                                        "tagsText", "startAt", "endAt"])
        let more = json.merging(["latitude": 41.0, "attachments": "fictional"]) { $1 }
        let read = try JSONDecoder().decode(PostingDraft.self, from: JSONSerialization.data(withJSONObject: more))
        XCTAssertEqual(read, fictional())
    }

    func testCutsTextAtTheWebLimitsWithoutSplittingACharacter() {
        var draft = PostingDraft()
        draft.title = String(repeating: "t", count: 139) + "👍🏽"
        draft.details = String(repeating: "d", count: 5001)
        draft.postalCode = "606011"
        draft.tagsText = String(repeating: "a", count: 1001)
        XCTAssertFalse(draft.isValid)
        let limited = draft.limited
        XCTAssertEqual(limited.title, String(repeating: "t", count: 139))
        XCTAssertEqual(limited.details.count, 5000)
        XCTAssertEqual(limited.postalCode, "60601")
        XCTAssertEqual(limited.tagsText.count, 1000)
        XCTAssertTrue(limited.isValid)
    }

    func testRepeatsTheWebRules() throws {
        XCTAssertEqual(try issues(PostingDraft()), [.title, .details, .location])
        XCTAssertEqual(try issues(fictional()), [])
        var draft = fictional(" \u{A0}\n")
        draft.details = "\u{FEFF}\t"
        XCTAssertEqual(try issues(draft), [.title, .details])
        draft = fictional()
        draft.postalCode = "00000"
        XCTAssertEqual(try issues(draft), [.unsupportedZIP])
        draft.postalCode = "606"
        XCTAssertEqual(try issues(draft), [.location])
        draft = fictional()
        draft.endAt = draft.startAt
        XCTAssertEqual(try issues(draft), [.timeOrder])
        draft.endAt = ""
        XCTAssertEqual(try issues(draft), [])
    }

    func testNamesTheCountyOfASmallZip() throws {
        let places = try PublicGeography(directory: geographyDirectory)
        XCTAssertEqual(places.postalArea("10111"),
                       PostalArea(countyId: "36061", county: "New York County", state: "New York", isSmall: true))
        XCTAssertEqual(places.postalArea("60601")?.isSmall, false)
        XCTAssertNil(places.postalArea("1011"))
    }

    func testLocalTimesKeepTheirClockTimeInAnyZone() throws {
        let chicago = try XCTUnwrap(TimeZone(identifier: "America/Chicago"))
        let date = try XCTUnwrap(LocalTime.date("2026-12-24T09:00", in: chicago))
        XCTAssertEqual(date, Date(server: "2026-12-24T15:00:00.000Z"))
        XCTAssertEqual(LocalTime.text(date, in: chicago), "2026-12-24T09:00")
        for text in ["", "tomorrow", "2026-02-30T09:00", "2026-12-24T25:00", "2026-12-24T09:00Z"] {
            XCTAssertNil(LocalTime.components(text), text)
        }
        // This time is skipped in Chicago, and a draft may have been written elsewhere.
        XCTAssertNotNil(LocalTime.date("2026-03-08T02:30", in: chicago))
    }

    func testNeverPrintsWhatWasTyped() {
        var dumped = ""
        dump(fictional(), to: &dumped)
        for text in ["\(fictional())", String(reflecting: fictional()), String(describing: [fictional()]),
                     String(describing: SavedDraft.found(fictional())), dumped] {
            XCTAssertFalse(text.contains(canary) || text.contains("soup"), "A draft was printed")
        }
    }
}

final class ProtectedFileTests: XCTestCase {
    private var parent: URL!
    private var directory: URL { parent.appendingPathComponent("draft", isDirectory: true) }

    override func setUp() {
        parent = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: parent) }

    func testIsLeftOutOfBackupsAndLeavesNothingBehind() throws {
        let file = ProtectedFile(directory: directory)
        XCTAssertNil(try file.read())
        try file.delete()
        for text in ["first \(canary)", "second \(canary)"] {
            try file.write(Data(text.utf8))
            XCTAssertEqual(try file.read(), Data(text.utf8))
            // Read through a new URL, because a URL keeps the values that were set through it.
            let values = try URL(fileURLWithPath: directory.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
            XCTAssertEqual(values.isExcludedFromBackup, true)
        }
        // What an interrupted write could leave.
        try Data(canary.utf8).write(to: directory.appendingPathComponent("leftover"))
        try file.delete()
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
        XCTAssertNil(try file.read())
    }

    func testAsksForAFileThatALockedPhoneCannotRead() throws {
        var options: [Data.WritingOptions] = []
        var file = ProtectedFile(directory: directory)
        file.calls.write = { options.append($2); try $0.write(to: $1) }
        try file.write(Data(canary.utf8))
        XCTAssertEqual(options, [[.atomic, .completeFileProtection]])
        file.calls.read = { _ in throw CocoaError(.fileReadNoPermission) }
        XCTAssertThrowsError(try file.read())
        XCTAssertEqual(try ProtectedFile(directory: directory).read(), Data(canary.utf8))
    }
}

@MainActor
final class PostDraftStoreTests: XCTestCase {
    private let file = MemoryBytes()
    private var time = Date(timeIntervalSince1970: 1_800_000_000)

    private func store(_ did: String? = one) -> PostDraftStore {
        let store = PostDraftStore(file: file, now: { self.time })
        if let did { store.keepOnly(did) }
        return store
    }

    func testOneAccountNeverGetsAnothersDraft() {
        let store = self.store()
        XCTAssertTrue(store.save(fictional(), for: one))
        XCTAssertEqual(self.store().load(one), .found(fictional()))
        XCTAssertEqual(store.load(two), .empty)
        XCTAssertFalse(store.save(fictional("Fictional other"), for: two))
        XCTAssertFalse(store.delete(two))
        XCTAssertEqual(store.load(one), .found(fictional()))
        store.keepOnly(two)
        XCTAssertNil(file.content)
        XCTAssertEqual(store.load(two), .empty)
        XCTAssertFalse(store.save(fictional(), for: one))
    }

    func testNothingIsReadOrWrittenBeforeSomeoneSignsIn() {
        _ = store().save(fictional(), for: one)
        let restarted = store(nil)
        XCTAssertEqual(restarted.load(one), .empty)
        XCTAssertFalse(restarted.save(fictional("Fictional late"), for: one))
        restarted.removeExpired()
        XCTAssertEqual(store().load(one), .found(fictional()))
    }

    func testLastsSevenDaysFromTheLastChange() {
        let store = self.store()
        _ = store.save(fictional(), for: one)
        time += 6 * 24 * 3600
        _ = store.save(fictional("Fictional change"), for: one)
        time += 7 * 24 * 3600 - 1
        XCTAssertEqual(store.load(one), .found(fictional("Fictional change")))
        time += 1
        XCTAssertEqual(store.load(one), .empty)
        XCTAssertNil(file.content)
    }

    func testExpiredAndDamagedDraftsAreDeletedWithoutASignIn() {
        _ = store().save(fictional(), for: one)
        time += 7 * 24 * 3600
        store(nil).removeExpired()
        XCTAssertNil(file.content)
        // A clock that was corrected a little loses nothing. One far off could keep a draft for too long.
        _ = store().save(fictional(), for: one)
        time -= 300
        XCTAssertEqual(store().load(one), .found(fictional()))
        time -= 1
        XCTAssertEqual(store().load(one), .empty)
        XCTAssertNil(file.content)
        for text in ["", "not json", "{}", #"{"owner":"\#(one)","savedAt":0,"draft":{}}"#] {
            file.content = Data(text.utf8)
            store(nil).removeExpired()
            XCTAssertNil(file.content, text)
        }
        var invalid = fictional()
        invalid.urgency = 6
        _ = store().save(invalid, for: one)
        XCTAssertEqual(store().load(one), .empty)
    }

    func testALockedPhoneIsNotTheSameAsNoDraft() {
        _ = store().save(fictional(), for: one)
        let kept = file.content
        file.locked = true
        let store = self.store()
        store.removeExpired()
        XCTAssertEqual(store.load(one), .unreadable)
        XCTAssertFalse(store.save(fictional("Fictional other"), for: one))
        XCTAssertFalse(store.save(PostingDraft(), for: one))
        XCTAssertEqual(file.content, kept)
        file.locked = false
        XCTAssertEqual(store.load(one), .found(fictional()))
        // Someone else signed in while it could not be read, so it goes as soon as its owner is known.
        file.locked = true
        store.keepOnly(two)
        XCTAssertEqual(store.load(two), .unreadable)
        file.locked = false
        XCTAssertEqual(store.load(two), .empty)
        XCTAssertNil(file.content)
    }

    func testSigningOutDeletesOnALockedPhoneToo() {
        let store = self.store()
        _ = store.save(fictional(), for: one)
        file.locked = true
        store.forget()
        XCTAssertNil(file.content)
        file.locked = false
        XCTAssertFalse(store.save(fictional(), for: one))
        XCTAssertNil(file.content)
    }

    func testAFailedDeletionIsRepeatedBeforeAnythingIsShown() {
        let store = self.store()
        _ = store.save(fictional(), for: one)
        file.keepsFiles = true
        store.forget()
        store.keepOnly(one)
        XCTAssertEqual(store.load(one), .unreadable)
        XCTAssertFalse(store.delete(one))
        file.keepsFiles = false
        XCTAssertEqual(store.load(one), .empty)
        XCTAssertNil(file.content)
    }

    func testAnUntouchedFormKeepsNothing() {
        let store = self.store()
        _ = store.save(fictional(), for: one)
        XCTAssertTrue(store.save(PostingDraft(), for: one))
        XCTAssertNil(file.content)
    }
}

@MainActor
final class PostComposerTests: XCTestCase {
    private let file = MemoryBytes()
    private var time = Date(timeIntervalSince1970: 1_800_000_000)
    private var drafts: PostDraftStore!

    override func setUp() async throws {
        drafts = PostDraftStore(file: file, now: { self.time })
        drafts.keepOnly(one)
    }

    private func composer() -> PostComposer {
        let directory = geographyDirectory
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        return PostComposer(did: one, posts: PostsAPI(api: api, did: one), drafts: drafts,
                            geography: { try PublicGeography(directory: directory) }, pause: {})
    }

    private func type(_ draft: PostingDraft, in composer: PostComposer) {
        composer.draft = draft
        composer.changed()
    }

    func testSavesAfterAPauseAndRestores() async {
        let first = composer()
        await first.open()
        XCTAssertEqual(first.phase, .writing)
        XCTAssertFalse(first.restored)
        type(fictional("Fictional s"), in: first)
        type(fictional(), in: first)
        XCTAssertNil(file.content)
        await first.saving?.value
        XCTAssertEqual(file.writes, 1)
        first.save()
        XCTAssertEqual(file.writes, 1)

        let second = composer()
        await second.open()
        XCTAssertTrue(second.restored)
        XCTAssertEqual(second.draft, fictional())
        XCTAssertNotNil(second.area)
        // Appearing again must not bring back older text.
        type(fictional("Fictional newer"), in: second)
        await second.open()
        XCTAssertEqual(second.draft.title, "Fictional newer")
        second.save()
        XCTAssertEqual(drafts.load(one), .found(fictional("Fictional newer")))
    }

    func testLimitsTextAndAsksAboutTheCountyAgainForAnotherZip() async {
        let composer = self.composer()
        await composer.open()
        var draft = fictional(String(repeating: "t", count: 200))
        draft.postalCode = "10111"
        type(draft, in: composer)
        XCTAssertEqual(composer.draft.title.count, 140)
        XCTAssertEqual(composer.area?.county, "New York County")
        composer.draft.countyInstead = true
        composer.changed()
        XCTAssertTrue(composer.draft.countyInstead)
        composer.save()
        let restored = self.composer()
        await restored.open()
        XCTAssertTrue(restored.draft.countyInstead)
        restored.draft.postalCode = "60601"
        restored.changed()
        XCTAssertFalse(restored.draft.countyInstead)
    }

    func testNamesWhatIsMissingUntilTheNextChange() async {
        let composer = self.composer()
        await composer.open()
        composer.check()
        XCTAssertEqual(composer.issues, [.title, .details, .location])
        type(fictional(), in: composer)
        XCTAssertNil(composer.issues)
        composer.check()
        XCTAssertEqual(composer.issues, [])
    }

    func testALockedPhoneShowsNoFormAndKeepsTheDraft() async {
        XCTAssertTrue(drafts.save(fictional(), for: one))
        file.locked = true
        let composer = self.composer()
        await composer.open()
        XCTAssertEqual(composer.phase, .unreadable)
        composer.save()
        composer.resume()
        XCTAssertEqual(composer.phase, .unreadable)
        file.locked = false
        composer.resume()
        XCTAssertEqual(composer.draft, fictional())

        // Text typed just before the phone locked is saved after it is unlocked.
        type(fictional("Fictional newer"), in: composer)
        file.locked = true
        composer.save()
        XCTAssertTrue(composer.saveFailed)
        file.locked = false
        composer.resume()
        XCTAssertFalse(composer.saveFailed)
        XCTAssertEqual(drafts.load(one), .found(fictional("Fictional newer")))
    }

    func testDeletedAndExpiredDraftsLeaveTheForm() async {
        let composer = self.composer()
        await composer.open()
        type(fictional(), in: composer)
        composer.save()
        file.keepsFiles = true
        composer.delete()
        XCTAssertTrue(composer.deleteFailed)
        XCTAssertEqual(composer.draft, fictional())
        file.keepsFiles = false
        composer.delete()
        XCTAssertFalse(composer.deleteFailed)
        XCTAssertEqual(composer.draft, PostingDraft())
        XCTAssertNil(file.content)

        type(fictional(), in: composer)
        composer.save()
        time += 7 * 24 * 3600
        composer.resume()
        XCTAssertEqual(composer.draft, PostingDraft())
        XCTAssertNil(file.content)
    }

    func testALateSaveCannotBringADraftBackAfterSignOut() async {
        let composer = self.composer()
        await composer.open()
        type(fictional(), in: composer)
        drafts.forget()
        await composer.saving?.value
        composer.save()
        XCTAssertNil(file.content)
        drafts.keepOnly(two)
        composer.save()
        XCTAssertNil(file.content)
    }
}
