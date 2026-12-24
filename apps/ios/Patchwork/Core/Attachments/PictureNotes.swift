import Foundation
import ImageIO

/// Takes out of a picture what a camera or an editor wrote beside it, among it the place where it was
/// taken. The pixels are copied as they are. Of the notes, only which way up a JPEG goes is written
/// back. The answer is nil for a picture that cannot be followed, so that nothing is sent unchecked.
enum PictureNotes {
    static func removed(from data: Data, kind: FileKind) -> Data? {
        let bytes = [UInt8](data)
        let kept: [UInt8]? = switch kind {
        case .jpeg: jpeg(bytes, orientation: orientation(of: data))
        case .png: png(bytes)
        case .webp: webp(bytes)
        case .gif: gif(bytes)
        case .pdf: nil
        }
        return kept.map { Data($0) }
    }

    private static func orientation(of data: Data) -> UInt8 {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let value = properties[kCGImagePropertyOrientation] as? Int, 2...8 ~= value else { return 1 }
        return UInt8(value)
    }

    /// Keeps the coding tables, the pixels and the color profile. Every other application segment and
    /// comment goes, and so does anything appended after the picture, such as a second one from a camera.
    private static func jpeg(_ bytes: [UInt8], orientation: UInt8) -> [UInt8]? {
        var out: [UInt8] = [0xFF, 0xD8]
        if orientation > 1 {
            // An EXIF segment that holds the orientation and nothing else.
            out += [0xFF, 0xE1, 0, 34]
            out += "Exif\0\0MM\0*".utf8
            out += [0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation, 0, 0, 0, 0, 0, 0]
        }
        var at = 2
        while at + 1 < bytes.count {
            guard bytes[at] == 0xFF else { return nil }
            let marker = bytes[at + 1]
            if marker == 0xFF {
                at += 1
                continue
            }
            if marker == 0xD9 { return out + [0xFF, 0xD9] }
            guard at + 3 < bytes.count else { return nil }
            let length = Int(bytes[at + 2]) << 8 | Int(bytes[at + 3])
            let end = at + 2 + length
            guard length >= 2, end <= bytes.count else { return nil }
            let content = bytes[(at + 4)..<end]
            let keep = switch marker {
            case 0xE0: content.starts(with: "JFIF\0".utf8)
            case 0xE2: content.starts(with: "ICC_PROFILE\0".utf8)
            // Adobe's note on how the colors are coded.
            case 0xEE: content.starts(with: "Adobe".utf8)
            case 0xE1, 0xE3...0xED, 0xEF, 0xFE: false
            default: true
            }
            if keep { out += bytes[at..<end] }
            at = end
            guard marker == 0xDA else { continue }
            // The pixels follow, up to the next marker.
            var next = at
            while next + 1 < bytes.count {
                let code = bytes[next + 1]
                if bytes[next] == 0xFF, code != 0, code != 0xFF, !(0xD0...0xD7 ~= code) { break }
                next += 1
            }
            // A file that was cut short has only pixels left.
            if next + 1 >= bytes.count { return out + bytes[at...] }
            out += bytes[at..<next]
            at = next
        }
        return nil
    }

    /// A length as PNG writes it. WebP writes the same bytes in the other order.
    private static func number(_ bytes: some Sequence<UInt8>) -> Int {
        bytes.reduce(0) { $0 << 8 | Int($1) }
    }

    private static func png(_ bytes: [UInt8]) -> [UInt8]? {
        let wanted: Set = ["IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "sBIT",
                           "bKGD", "pHYs", "acTL", "fcTL", "fdAT"]
        var out = Array(bytes.prefix(8)), at = 8
        while at + 12 <= bytes.count {
            let end = at + 12 + number(bytes[at..<(at + 4)])
            guard end <= bytes.count else { return nil }
            let type = String(decoding: bytes[(at + 4)..<(at + 8)], as: UTF8.self)
            if wanted.contains(type) { out += bytes[at..<end] }
            if type == "IEND" { return out }
            at = end
        }
        return nil
    }

    private static func webp(_ bytes: [UInt8]) -> [UInt8]? {
        func size(at: Int) -> Int { number(bytes[at..<(at + 4)].reversed()) }
        let limit = size(at: 4) + 8
        guard limit <= bytes.count else { return nil }
        var out = Array(bytes.prefix(12)), at = 12
        while at + 8 <= limit {
            let type = String(decoding: bytes[at..<(at + 4)], as: UTF8.self), length = size(at: at + 4)
            guard at + 8 + length <= limit else { return nil }
            let end = min(at + 8 + length + length % 2, limit)
            if ["VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP"].contains(type) {
                var chunk = Array(bytes[at..<end])
                // These bits say that EXIF and XMP notes follow. They no longer do.
                if type == "VP8X", chunk.count > 8 { chunk[8] &= ~0x0C }
                out += chunk
            }
            at = end
        }
        guard out.count > 12 else { return nil }
        let left = out.count - 8
        out.replaceSubrange(4..<8, with: (0..<4).map { UInt8(left >> ($0 * 8) & 0xFF) })
        return out
    }

    /// Comments and application notes go. The one that says how often an animation repeats stays.
    private static func gif(_ bytes: [UInt8]) -> [UInt8]? {
        func table(_ flags: UInt8) -> Int { flags & 0x80 == 0 ? 0 : 3 << (Int(flags & 7) + 1) }
        /// Past the blocks that each start with their length, up to the empty one.
        func skip(_ from: Int) -> Int? {
            var at = from
            while at < bytes.count {
                if bytes[at] == 0 { return at + 1 }
                at += Int(bytes[at]) + 1
            }
            return nil
        }
        guard bytes.count > 13 else { return nil }
        var at = 13 + table(bytes[10])
        guard at <= bytes.count else { return nil }
        var out = Array(bytes[..<at])
        while at < bytes.count, bytes[at] != 0x3B {
            switch bytes[at] {
            case 0x2C:
                guard at + 9 < bytes.count, let end = skip(at + 11 + table(bytes[at + 9])) else { return nil }
                out += bytes[at..<end]
                at = end
            case 0x21:
                guard at + 2 < bytes.count, let end = skip(at + 2) else { return nil }
                let repeats = bytes[at + 1] == 0xFF && end >= at + 14
                    && ["NETSCAPE2.0", "ANIMEXTS1.0"].contains(String(decoding: bytes[(at + 3)..<(at + 14)], as: UTF8.self))
                // 0xF9 times a frame and 0x01 draws text.
                if bytes[at + 1] == 0xF9 || bytes[at + 1] == 0x01 || repeats { out += bytes[at..<end] }
                at = end
            default:
                return nil
            }
        }
        return out + [0x3B]
    }
}
