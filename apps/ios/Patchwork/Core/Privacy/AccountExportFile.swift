import Foundation

/// The one copy of a data export that the share sheet needs. iOS keeps it unreadable while the phone is
/// locked, in a temporary folder that backups leave out. It exists only while its owner shares it.
@MainActor
final class AccountExportFile: AccountData {
    /// The screen and sign-in must use the same one.
    static let onThisPhone = AccountExportFile(file: ProtectedFile(
        directory: .temporaryDirectory.appendingPathComponent("account-export-v1", isDirectory: true),
        name: "patchwork-account-export.json"))

    private let file: ProtectedFile
    private var owner: String?

    init(file: ProtectedFile) { self.file = file }

    func write(_ content: Data, for did: String) throws -> URL {
        do { try file.write(content) } catch {
            remove()
            throw error
        }
        owner = did
        return file.file
    }

    /// False when it is still there.
    @discardableResult
    func remove() -> Bool {
        owner = nil
        return (try? file.delete()) != nil
    }

    func keepOnly(_ did: String) {
        if owner != did { remove() }
    }

    func forget() { remove() }
    func sessionEnded() { remove() }
}

/// The saved copies of public lists. They hold nothing private, but they can show the posts of an account
/// that was closed since, and which area the last person looked at.
struct SavedListings: AccountData {
    let cache: DiscoveryCache

    /// The copies have no owner. The two steps below cover every change of person.
    func keepOnly(_ did: String) {}
    func forget() { cache.removeAll() }
    func signedInAfresh() { cache.removeAll() }
}
