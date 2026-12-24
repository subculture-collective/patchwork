import Foundation
import Security

/// The one credential the app holds: a Patchwork session of at most an hour. Never print or log it.
struct NativeSession: Codable, Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let token: String
    let expiresAt: Date
    /// The server that issued it. A session is never sent to another one.
    let apiBase: String
    /// Set before a request to close the account leaves, and until the server shows that the account is open.
    var closing: Bool?

    var description: String { "NativeSession(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

protocol SessionStore {
    /// Nil when nothing is stored. Throws when the phone cannot say, for example while it is locked.
    func read() throws -> NativeSession?
    func write(_ session: NativeSession) throws
    func clear()
}

/// The three system calls, so tests can check what they are asked for.
struct Keychain {
    var add: ([CFString: Any]) -> OSStatus = { SecItemAdd($0 as CFDictionary, nil) }
    var delete: ([CFString: Any]) -> OSStatus = { SecItemDelete($0 as CFDictionary) }
    var copy: ([CFString: Any]) -> (OSStatus, Data?) = { query in
        var found: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &found)
        return (status, found as? Data)
    }
}

/// A small record in the Keychain, readable only on this phone and while it is unlocked. Backups never hold it in a
/// form that another phone could read.
struct KeychainRecord: ProtectedBytes {
    /// Set while the record is stored. The Keychain outlives the app, but this does not, so a reinstalled app starts
    /// without the record. It also covers a deletion that failed.
    let marker: String

    private let keychain: Keychain
    private let defaults: UserDefaults
    private let item: [CFString: Any]

    init(service: String, marker: String, keychain: Keychain = Keychain(), defaults: UserDefaults = .standard) {
        self.marker = marker
        self.keychain = keychain
        self.defaults = defaults
        item = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: "patchwork",
            kSecAttrSynchronizable: false,
            kSecUseDataProtectionKeychain: true
        ]
    }

    func read() throws -> Data? {
        guard defaults.bool(forKey: marker) else {
            delete()
            return nil
        }
        let (status, data) = keychain.copy(item.merging([kSecReturnData: true, kSecMatchLimit: kSecMatchLimitOne]) { $1 })
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data else { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        return data
    }

    func write(_ content: Data) throws {
        delete()
        let status = keychain.add(item.merging([
            kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData: content
        ]) { $1 })
        guard status == errSecSuccess else { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        defaults.set(true, forKey: marker)
    }

    func delete() {
        defaults.removeObject(forKey: marker)
        _ = keychain.delete(item)
    }
}

/// Keeps the session in the Keychain.
struct KeychainSessionStore: SessionStore {
    static let marker = "nativeSessionStored"

    private let record: KeychainRecord

    init(keychain: Keychain = Keychain(), defaults: UserDefaults = .standard) {
        record = KeychainRecord(service: "native-session-v1", marker: Self.marker, keychain: keychain, defaults: defaults)
    }

    func read() throws -> NativeSession? {
        guard let data = try record.read() else { return nil }
        guard let session = try? JSONDecoder().decode(NativeSession.self, from: data) else {
            clear()
            return nil
        }
        return session
    }

    func write(_ session: NativeSession) throws { try record.write(JSONEncoder().encode(session)) }

    func clear() { record.delete() }
}
