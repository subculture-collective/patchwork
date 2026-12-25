import Foundation

/// One small private record kept on this phone.
protocol ProtectedBytes {
    /// Nil when nothing is saved. Throws when the phone cannot say, for example while it is locked.
    func read() throws -> Data?
    func write(_ content: Data) throws
    func delete() throws
}

/// The two system calls that a locked phone refuses, so tests can check what they are asked for.
struct FileCalls {
    var read: (URL) throws -> Data = { try Data(contentsOf: $0) }
    var write: (Data, URL, Data.WritingOptions) throws -> Void = { try $0.write(to: $1, options: $2) }
}

/// A file that iOS encrypts and makes unreadable while the phone is locked. It has a directory of its
/// own, which backups leave out. The mark is on the directory because each write replaces the file.
struct ProtectedFile: ProtectedBytes {
    let directory: URL
    var name = "record"
    var calls = FileCalls()

    /// In Application Support, which the system never empties.
    static func onThisPhone(directory name: String) -> ProtectedFile {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return ProtectedFile(directory: support.appendingPathComponent(name, isDirectory: true))
    }

    var file: URL { directory.appendingPathComponent(name) }

    func read() throws -> Data? {
        do { return try calls.read(file) } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return nil
        }
    }

    func write(_ content: Data) throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var excluded = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try excluded.setResourceValues(values)
        try calls.write(content, file, [.atomic, .completeFileProtection])
    }

    /// Also removes what a write that was cut short may have left beside the file. A locked phone allows it.
    func delete() throws {
        do { try FileManager.default.removeItem(at: directory) } catch let error as CocoaError where error.code == .fileNoSuchFile {
            // There was nothing.
        }
    }
}
