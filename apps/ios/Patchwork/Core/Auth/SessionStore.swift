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

/// Keeps the session in the Keychain, readable only on this phone and while it is unlocked.
struct KeychainSessionStore: SessionStore {
    /// Set while a session is stored. The Keychain outlives the app, but this does not, so a
    /// reinstalled app starts signed out. It also covers a sign-out whose deletion failed.
    static let marker = "nativeSessionStored"

    private let keychain: Keychain
    private let defaults: UserDefaults
    private let item: [CFString: Any] = [
        kSecClass: kSecClassGenericPassword,
        kSecAttrService: "native-session-v1",
        kSecAttrAccount: "patchwork",
        kSecAttrSynchronizable: false,
        kSecUseDataProtectionKeychain: true
    ]

    init(keychain: Keychain = Keychain(), defaults: UserDefaults = .standard) {
        self.keychain = keychain
        self.defaults = defaults
    }

    func read() throws -> NativeSession? {
        guard defaults.bool(forKey: Self.marker) else {
            clear()
            return nil
        }
        let (status, data) = keychain.copy(item.merging([kSecReturnData: true, kSecMatchLimit: kSecMatchLimitOne]) { $1 })
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data else { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        guard let session = try? JSONDecoder().decode(NativeSession.self, from: data) else {
            clear()
            return nil
        }
        return session
    }

    func write(_ session: NativeSession) throws {
        let data = try JSONEncoder().encode(session)
        clear()
        let status = keychain.add(item.merging([
            kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData: data
        ]) { $1 })
        guard status == errSecSuccess else { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        defaults.set(true, forKey: Self.marker)
    }

    func clear() {
        defaults.removeObject(forKey: Self.marker)
        _ = keychain.delete(item)
    }
}
