import Foundation
import ImageIO
import PDFKit

/// The kinds of file that the server takes, told apart by their first bytes and never by their name.
enum FileKind: String {
    case jpeg = "image/jpeg", png = "image/png", gif = "image/gif", webp = "image/webp", pdf = "application/pdf"

    init?(content: Data) {
        let head = [UInt8](content.prefix(12))
        func starts(_ text: String, at offset: Int = 0) -> Bool { head.dropFirst(offset).starts(with: text.utf8) }
        if head.starts(with: [0xFF, 0xD8, 0xFF]) {
            self = .jpeg
        } else if head.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) {
            self = .png
        } else if starts("GIF87a") || starts("GIF89a") {
            self = .gif
        } else if starts("RIFF"), starts("WEBP", at: 8) {
            self = .webp
        } else if starts("%PDF-") {
            self = .pdf
        } else {
            return nil
        }
    }

    var fileExtension: String {
        switch self {
        case .jpeg: "jpg"
        case .png: "png"
        case .gif: "gif"
        case .webp: "webp"
        case .pdf: "pdf"
        }
    }
}

/// Why a chosen file is not sent.
enum FileProblem: Error, Equatable {
    case empty, wrongKind, tooLarge, tooManyPixels, lockedPDF, unreadable
}

/// A chosen file that passed the server's rules, held in memory. A picture no longer says where it was
/// taken; a PDF is as it was.
struct PickedFile: Equatable {
    static let maximumBytes = 10 * 1024 * 1024
    /// The server's scanner does not take a larger picture.
    static let maximumPixels = 40_000_000

    let name: String
    let kind: FileKind
    let content: Data

    static func checked(_ data: Data, name: String? = nil) throws -> PickedFile {
        guard !data.isEmpty else { throw FileProblem.empty }
        guard let kind = FileKind(content: data) else { throw FileProblem.wrongKind }
        guard data.count <= maximumBytes else { throw FileProblem.tooLarge }
        var content = data
        if kind == .pdf {
            // The scanner cannot check a PDF that is encrypted.
            if PDFDocument(data: data)?.isEncrypted == true { throw FileProblem.lockedPDF }
        } else {
            if pixels(in: data) > maximumPixels { throw FileProblem.tooManyPixels }
            guard let cleaned = PictureNotes.removed(from: data, kind: kind) else { throw FileProblem.unreadable }
            content = cleaned
        }
        return PickedFile(name: safeName(name, kind), kind: kind, content: content)
    }

    /// A file from the file importer. No more than the limit is read into memory.
    static func read(_ url: URL) throws -> PickedFile {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var data = Data()
        while data.count <= maximumBytes,
              let more = try handle.read(upToCount: maximumBytes + 1 - data.count), !more.isEmpty {
            data.append(more)
        }
        return try checked(data, name: url.lastPathComponent)
    }

    /// The server takes 255 characters and no control characters.
    private static func safeName(_ given: String?, _ kind: FileKind) -> String {
        let printable = (given ?? "").unicodeScalars.filter { $0.properties.generalCategory != .control }
        var name = String(String.UnicodeScalarView(printable)).trimmingCharacters(in: .whitespacesAndNewlines)
        while name.utf16.count > 255 { name.removeLast() }
        if !name.isEmpty { return name }
        return (kind == .pdf ? "file." : "image.") + kind.fileExtension
    }

    private static func pixels(in data: Data) -> Int {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int else { return 0 }
        return width * height
    }
}

/// The app writes no file of a member's: what is chosen, sent or opened stays in memory. The system's
/// pickers can leave copies in the app's temporary directory, so that is emptied after a choice, when
/// the files screen closes and at every start. Backups never include it.
enum PickerCopies {
    static func delete(in directory: URL = FileManager.default.temporaryDirectory) {
        let files = FileManager.default
        for item in (try? files.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? [] {
            try? files.removeItem(at: item)
        }
    }
}
