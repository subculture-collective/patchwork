package org.example.patchwork.shell.attachments

import java.io.ByteArrayOutputStream

/**
 * Takes out of a picture what a camera or an editor wrote beside it, among it the place where it was taken.
 * The pixels are copied as they are. Of the notes, only which way up a JPEG goes is written back. The answer
 * is null for a picture that cannot be followed, so that nothing is sent unchecked. The iOS app does the same.
 */
object PictureNotes {
    fun removed(bytes: ByteArray, type: String): ByteArray? = try {
        when (type) {
            "image/jpeg" -> jpeg(bytes)
            "image/png" -> png(bytes)
            "image/webp" -> webp(bytes)
            "image/gif" -> gif(bytes)
            else -> null
        }
    } catch (_: IndexOutOfBoundsException) { null }

    private fun ByteArray.at(index: Int) = this[index].toInt() and 0xFF
    /** [count] bytes as one number, with the first one highest unless [little]. */
    private fun ByteArray.number(from: Int, count: Int, little: Boolean = false): Long =
        (0 until count).fold(0L) { sum, step -> sum shl 8 or at(from + if (little) count - 1 - step else step).toLong() }
    private fun ByteArray.text(from: Int, count: Int) = String(this, from, count, Charsets.ISO_8859_1)
    private fun ByteArray.says(from: Int, end: Int, text: String) = from + text.length <= end && text(from, text.length) == text
    private fun ByteArrayOutputStream.copy(bytes: ByteArray, from: Int, end: Int) = write(bytes, from, end - from)
    private fun raw(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private const val EXIF = "Exif\u0000\u0000"

    /**
     * Keeps the coding tables, the pixels and the color profile. Every other application segment and comment
     * goes, and so does anything appended after the picture, such as a second one from a camera.
     */
    private fun jpeg(bytes: ByteArray): ByteArray? {
        val kept = ByteArrayOutputStream(bytes.size)
        var orientation = 1
        var at = 2
        while (true) {
            if (bytes.at(at) != 0xFF) return null
            val marker = bytes.at(at + 1)
            if (marker == 0xFF) { at++; continue }
            if (marker == 0xD9) { kept.write(raw(0xFF, 0xD9)); break }
            val content = at + 4
            val length = bytes.number(at + 2, 2).toInt()
            val end = at + 2 + length
            if (length < 2 || end > bytes.size) return null
            val keep = when (marker) {
                0xE0 -> bytes.says(content, end, "JFIF\u0000")
                0xE2 -> bytes.says(content, end, "ICC_PROFILE\u0000")
                // Adobe's note on how the colors are coded.
                0xEE -> bytes.says(content, end, "Adobe")
                0xE1, in 0xE3..0xEF, 0xFE -> false
                else -> true
            }
            if (keep) kept.copy(bytes, at, end)
            if (marker == 0xE1 && orientation == 1 && bytes.says(content, end, EXIF)) {
                orientation = orientation(bytes.copyOfRange(content + EXIF.length, end))
            }
            at = end
            if (marker != 0xDA) continue
            // The pixels follow, up to the next marker.
            while (at + 1 < bytes.size && (bytes.at(at) != 0xFF || bytes.at(at + 1).let { it == 0 || it == 0xFF || it in 0xD0..0xD7 })) at++
            // A file that was cut short has only pixels left.
            val cut = at + 1 >= bytes.size
            kept.copy(bytes, end, if (cut) bytes.size else at)
            if (cut) break
        }
        val out = ByteArrayOutputStream(kept.size() + 40)
        out.write(raw(0xFF, 0xD8))
        // An EXIF segment that holds the orientation and nothing else.
        if (orientation > 1) out.write(raw(0xFF, 0xE1, 0, 34) + "${EXIF}MM\u0000*".toByteArray(Charsets.ISO_8859_1) +
            raw(0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation, 0, 0, 0, 0, 0, 0))
        kept.writeTo(out)
        return out.toByteArray()
    }

    /** The orientation in the first list of an EXIF note, or 1 when it has none or cannot be read. */
    private fun orientation(note: ByteArray): Int = try {
        val little = note.text(0, 2) == "II"
        val list = note.number(4, 4, little).toInt()
        (0 until note.number(list, 2, little).toInt()).map { list + 2 + it * 12 }
            .firstOrNull { note.number(it, 2, little) == 0x0112L }
            ?.let { note.number(it + 8, 2, little).toInt() }?.takeIf { it in 2..8 } ?: 1
    } catch (_: IndexOutOfBoundsException) { 1 }

    private val pngKept = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "sBIT", "bKGD",
        "pHYs", "acTL", "fcTL", "fdAT")

    private fun png(bytes: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream(bytes.size)
        out.copy(bytes, 0, 8)
        var at = 8
        while (true) {
            val end = at + 12 + bytes.number(at, 4)
            if (end > bytes.size) return null
            val type = bytes.text(at + 4, 4)
            if (type in pngKept) out.copy(bytes, at, end.toInt())
            if (type == "IEND") return out.toByteArray()
            at = end.toInt()
        }
    }

    private val webpKept = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP")

    private fun webp(bytes: ByteArray): ByteArray? {
        val limit = bytes.number(4, 4, little = true) + 8
        if (limit > bytes.size) return null
        val out = ByteArrayOutputStream(bytes.size)
        out.copy(bytes, 0, 12)
        var at = 12
        while (at + 8 <= limit) {
            val length = bytes.number(at + 4, 4, little = true)
            if (at + 8 + length > limit) return null
            val end = minOf(at + 8 + length + length % 2, limit).toInt()
            val type = bytes.text(at, 4)
            if (type in webpKept) {
                val chunk = bytes.copyOfRange(at, end)
                // These bits say that EXIF and XMP notes follow. They no longer do.
                if (type == "VP8X" && chunk.size > 8) chunk[8] = (chunk.at(8) and 0x0C.inv()).toByte()
                out.write(chunk)
            }
            at = end
        }
        if (out.size() <= 12) return null
        return out.toByteArray().also { file ->
            for (step in 0..3) file[4 + step] = (file.size - 8 shr step * 8).toByte()
        }
    }

    /** Comments and application notes go. The one that says how often an animation repeats stays. */
    private fun gif(bytes: ByteArray): ByteArray? {
        fun table(flags: Int) = if (flags and 0x80 == 0) 0 else 3 shl (flags and 7) + 1
        /** Past the blocks that each start with their length, up to the empty one. */
        fun skip(from: Int): Int {
            var at = from
            while (bytes.at(at) != 0) at += bytes.at(at) + 1
            return at + 1
        }
        val out = ByteArrayOutputStream(bytes.size)
        var at = 13 + table(bytes.at(10))
        out.copy(bytes, 0, at)
        while (at < bytes.size && bytes.at(at) != 0x3B) {
            val end = when (bytes.at(at)) {
                0x2C -> skip(at + 11 + table(bytes.at(at + 9)))
                0x21 -> skip(at + 2)
                else -> return null
            }
            // 0xF9 times a frame and 0x01 draws text.
            val keep = bytes.at(at) == 0x2C || when (bytes.at(at + 1)) {
                0xF9, 0x01 -> true
                0xFF -> bytes.says(at + 3, end, "NETSCAPE2.0") || bytes.says(at + 3, end, "ANIMEXTS1.0")
                else -> false
            }
            if (keep) out.copy(bytes, at, end)
            at = end
        }
        out.write(0x3B)
        return out.toByteArray()
    }
}
