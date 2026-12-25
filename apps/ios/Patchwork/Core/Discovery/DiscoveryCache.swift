import CryptoKit
import Foundation

/// Lists of public listings, kept for a day so that they can be read without a connection.
/// Only `PublicPage` values go in: never an answer's raw body, a session or anything private.
struct DiscoveryCache {
    static let lifetime: TimeInterval = 24 * 60 * 60
    static let entryLimit = 20
    static let entryBytes = 256 * 1024

    let directory: URL
    var now: () -> Date = Date.init

    /// In Caches, which the system may empty at any time.
    static var onThisPhone: DiscoveryCache {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        return DiscoveryCache(directory: caches.appendingPathComponent("public-discovery-v1", isDirectory: true))
    }

    static func isCurrent(_ fetchedAt: Date, at time: Date) -> Bool {
        let age = time.timeIntervalSince(fetchedAt)
        return age >= 0 && age < lifetime
    }

    func read(_ key: URL) -> PublicPage? {
        let file = file(key)
        guard let data = try? Data(contentsOf: file) else { return nil }
        guard data.count <= Self.entryBytes, let page = try? JSONDecoder().decode(PublicPage.self, from: data),
              page.listings.count <= DiscoveryQuery.pageSize, Self.isCurrent(page.fetchedAt, at: now()) else {
            try? FileManager.default.removeItem(at: file)
            return nil
        }
        return page
    }

    /// Keeping a copy is best effort: discovery works without it.
    func write(_ page: PublicPage, for key: URL) {
        let files = FileManager.default
        guard let data = try? JSONEncoder().encode(page), data.count <= Self.entryBytes else {
            // An older copy must not stand in for a newer list that does not fit.
            try? files.removeItem(at: file(key))
            return
        }
        try? files.createDirectory(at: directory, withIntermediateDirectories: true)
        var excluded = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? excluded.setResourceValues(values)
        let target = file(key)
        guard (try? data.write(to: target, options: .atomic)) != nil else { return }
        try? files.setAttributes([.modificationDate: page.fetchedAt], ofItemAtPath: target.path)
        trim()
    }

    func removeAll() { try? FileManager.default.removeItem(at: directory) }

    /// Removes expired lists, then the oldest ones over the limit. A file's date is its fetch time.
    private func trim() {
        let files = FileManager.default
        let entries = (try? files.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])) ?? []
        let newestFirst = entries.map { url in
            (url: url, date: (try? url.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .distantPast)
        }.sorted { $0.date > $1.date }
        for (index, entry) in newestFirst.enumerated()
        where index >= Self.entryLimit || !Self.isCurrent(entry.date, at: now()) {
            try? files.removeItem(at: entry.url)
        }
    }

    private func file(_ key: URL) -> URL {
        let name = SHA256.hash(data: Data(key.absoluteString.utf8)).map { String(format: "%02x", $0) }.joined()
        return directory.appendingPathComponent(name + ".json")
    }
}
