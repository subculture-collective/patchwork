package org.example.patchwork.shell.attachments

import org.junit.Assert.*
import org.junit.Test

/** What goes and what stays, on files made of the parts that count. AttachmentsJourneyTest does it with a real photo. */
class PictureNotesTest {
    private val note = "Fictional Street 1, 41.5 N 87.5 W"
    private fun raw(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun raw(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun String.repeated() = raw(length) + raw(this)
    private fun removed(bytes: ByteArray) = PictureNotes.removed(bytes, contentType(bytes)!!)

    private fun segment(marker: Int, content: ByteArray) =
        raw(0xFF, marker, content.size + 2 shr 8, content.size + 2 and 0xFF) + content
    /** An EXIF note with a place in it and, in the byte order given, which way up the picture goes. */
    private fun exif(orientation: Int, little: Boolean): ByteArray {
        fun number(value: Int, count: Int) = ByteArray(count) { (value shr 8 * if (little) it else count - 1 - it).toByte() }
        fun entry(tag: Int, type: Int, value: ByteArray) = number(tag, 2) + number(type, 2) + number(1, 4) + value
        return segment(0xE1, raw("Exif\u0000\u0000") + raw(if (little) "II" else "MM") + number(42, 2) + number(8, 4) +
            number(2, 2) + entry(0x0112, 3, number(orientation, 2) + raw(0, 0)) + entry(0x8825, 4, number(38, 4)) + number(0, 4) + raw(note))
    }

    private val start = raw(0xFF, 0xD8)
    private val end = raw(0xFF, 0xD9)
    private val header = segment(0xE0, raw("JFIF\u0000fictional"))
    private val colors = segment(0xE2, raw("ICC_PROFILE\u0000fictional"))
    private val tables = segment(0xDB, raw("tables"))
    // In the pixels, a zero or a restart marker after 0xFF is no end.
    private val pixels = segment(0xDA, raw("scan")) + raw("pixels") + raw(0xFF, 0x00, 1, 0xFF, 0xD3) + raw("more")
    private fun upright(orientation: Int) = segment(0xE1, raw("Exif\u0000\u0000MM\u0000*") +
        raw(0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation, 0, 0, 0, 0, 0, 0))

    @Test fun aJpegLosesItsPlaceAndStaysTheSameWayUp() {
        for (little in listOf(true, false)) {
            val taken = start + header + exif(6, little) + segment(0xE1, raw("http://ns.adobe.com/xap/1.0/\u0000$note")) + colors +
                segment(0xE2, raw("MPF\u0000$note")) + segment(0xED, raw(note)) + tables + pixels + segment(0xFE, raw(note)) + pixels + end +
                // Cameras append a second picture or a film, with notes of its own.
                start + exif(6, little) + end
            assertArrayEquals(start + upright(6) + header + colors + tables + pixels + pixels + end, removed(taken))
        }
        val plain = start + header + tables + pixels + end
        assertArrayEquals(plain, removed(start + header + exif(1, true) + tables + pixels + end))
        assertArrayEquals(plain, removed(start + header + segment(0xE1, raw("Exif\u0000\u0000II")) + tables + pixels + end))
        assertArrayEquals(plain, removed(plain))
        // A file that was cut short has only pixels left.
        assertArrayEquals(start + tables + pixels, removed(start + tables + pixels))
    }

    @Test fun aPngLosesItsNotes() {
        fun chunk(type: String, content: String) = raw(0, 0, 0, content.length) + raw(type + content + "CRC.")
        val first = raw("\u0089PNG\r\n\u001a\n") + chunk("IHDR", "head")
        val rest = chunk("IDAT", "pixels") + chunk("IEND", "")
        assertArrayEquals(first + rest,
            removed(first + chunk("eXIf", note) + chunk("tEXt", note) + chunk("iTXt", note) + rest + raw(note)))
    }

    @Test fun aWebpLosesItsNotesAndNoLongerPromisesThem() {
        fun chunk(type: String, content: ByteArray) =
            raw(type) + raw(content.size, 0, 0, 0) + content + ByteArray(content.size % 2)
        fun webp(chunks: ByteArray) = raw("RIFF") + raw(chunks.size + 4, 0, 0, 0) + raw("WEBP") + chunks
        fun features(flags: Int) = chunk("VP8X", raw(flags, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        val pixels = chunk("VP8 ", raw(1, 2, 3))
        assertArrayEquals(webp(features(0x10) + pixels),
            removed(webp(features(0x1C) + pixels + chunk("EXIF", raw(note)) + chunk("XMP ", raw(note))) + raw(note)))
    }

    @Test fun aGifKeepsItsFramesAndLosesItsNotes() {
        // Two colors, so six bytes of them follow the head.
        val head = raw("GIF89a") + raw(1, 0, 1, 0, 0x80, 0, 0, 1, 2, 3, 4, 5, 6)
        val repeats = raw(0x21, 0xFF) + "NETSCAPE2.0".repeated() + raw(3, 1, 0, 0, 0)
        val frame = raw(0x21, 0xF9, 4, 0, 10, 0, 0, 0) + raw(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 0x01, 0)
        val comment = raw(0x21, 0xFE) + note.repeated() + raw(0)
        val application = raw(0x21, 0xFF) + "XMP DataXMP".repeated() + note.repeated() + raw(0)
        assertArrayEquals(head + repeats + frame + raw(0x3B),
            removed(head + comment + repeats + application + frame + raw(0x3B) + raw(note)))
    }

    /** Whatever a file claims, the answer is a picture or a refusal. */
    @Test fun aPictureThatCannotBeFollowedIsRefused() {
        val broken = listOf(raw(0xFF, 0xD8, 0xFF), start + raw(0xFF, 0xE1, 0xFF, 0xFF, 1), start + raw(0xFF, 0xE1, 0, 1), start + header + raw(note),
            raw("\u0089PNG\r\n\u001a\n"), raw("\u0089PNG\r\n\u001a\n\u00ff\u00ff\u00ff\u00ffIDAT"), raw("RIFF\u00ff\u00ff\u00ff\u00ffWEBPVP8 "),
            raw("RIFF\u000c\u0000\u0000\u0000WEBPVP8 \u00ff\u00ff\u00ff\u00ff"), raw("GIF89a"), raw("GIF89a") + raw(1, 0, 1, 0, 0, 0, 0, 0x21, 0xFE, 9))
        for (bytes in broken) assertNull(removed(bytes))
        assertNull(PictureNotes.removed(raw("%PDF-"), PDF))
    }
}
