import Security
import XCTest
@testable import PatchworkCore

final class SessionStoreTests: XCTestCase {
    private let session = NativeSession(token: String(repeating: "s", count: 43),
        expiresAt: Date(timeIntervalSince1970: 1_794_834_000.123), apiBase: "https://api.example.test")
    private let suite = "SessionStoreTests"
    private var defaults: UserDefaults!
    private var stored: [CFString: Any]?
    private var status = errSecSuccess
    private var deletions = 0

    override func setUp() {
        defaults = UserDefaults(suiteName: suite)
        defaults.removePersistentDomain(forName: suite)
    }

    override func tearDown() { defaults.removePersistentDomain(forName: suite) }

    private func store() -> KeychainSessionStore {
        KeychainSessionStore(keychain: Keychain(
            add: { self.stored = self.status == errSecSuccess ? $0 : nil; return self.status },
            delete: { _ in
                self.deletions += 1
                if self.status == errSecSuccess { self.stored = nil }
                return self.status
            },
            copy: { _ in
                if self.status != errSecSuccess { return (self.status, nil) }
                return self.stored.map { (errSecSuccess, $0[kSecValueData] as? Data) } ?? (errSecItemNotFound, nil)
            }), defaults: defaults)
    }

    func testSessionStaysOnThisPhoneAndIsReadableOnlyWhileUnlocked() throws {
        try store().write(session)
        let item = try XCTUnwrap(stored)
        XCTAssertEqual(item[kSecAttrAccessible] as! CFString, kSecAttrAccessibleWhenUnlockedThisDeviceOnly)
        XCTAssertEqual(item[kSecAttrSynchronizable] as? Bool, false)
        XCTAssertEqual(try store().read(), session)
        let kept = String(describing: defaults.persistentDomain(forName: suite))
        XCTAssertFalse(kept.contains(session.token))
    }

    func testReinstalledAppDoesNotFindTheEarlierSession() throws {
        try store().write(session)
        defaults.removePersistentDomain(forName: suite)
        XCTAssertNil(try store().read())
        XCTAssertNil(stored)
    }

    func testRecordsOfAReinstalledAppAreGoneAndEachHasItsOwnMarker() throws {
        let keychain = Keychain(add: { self.stored = $0; return errSecSuccess }, delete: { _ in self.stored = nil; return errSecSuccess },
                                copy: { _ in (errSecSuccess, self.stored?[kSecValueData] as? Data) })
        let record = KeychainRecord(service: "fictional", marker: "fictionalStored", keychain: keychain, defaults: defaults)
        try record.write(Data("fictional".utf8))
        XCTAssertEqual(stored?[kSecAttrService] as? String, "fictional")
        XCTAssertEqual(try record.read(), Data("fictional".utf8))
        XCTAssertFalse(defaults.bool(forKey: KeychainSessionStore.marker))
        defaults.removePersistentDomain(forName: suite)
        XCTAssertNil(try record.read())
        XCTAssertNil(stored)
    }

    func testLockedPhoneIsNotTheSameAsSignedOut() throws {
        try store().write(session)
        let before = deletions
        status = errSecInteractionNotAllowed
        XCTAssertThrowsError(try store().read())
        XCTAssertEqual(deletions, before)
        status = errSecSuccess
        XCTAssertEqual(try store().read(), session)
    }

    func testSignOutHoldsEvenWhenTheKeychainCannotDelete() throws {
        try store().write(session)
        status = errSecInteractionNotAllowed
        store().clear()
        status = errSecSuccess
        XCTAssertNotNil(stored)
        XCTAssertNil(try store().read())
        XCTAssertNil(stored)
    }

    func testRefusedOrDamagedStorageKeepsNothing() throws {
        status = errSecNotAvailable
        XCTAssertThrowsError(try store().write(session))
        status = errSecSuccess
        XCTAssertNil(try store().read())
        try store().write(session)
        stored?[kSecValueData] = Data("damaged".utf8)
        XCTAssertNil(try store().read())
        XCTAssertNil(stored)
    }

    func testSessionNeverPrintsItsToken() {
        var dumped = ""
        dump(session, to: &dumped)
        for text in ["\(session)", String(reflecting: session), String(describing: [session]), dumped] {
            XCTAssertFalse(text.contains(session.token), text)
        }
    }
}
