package org.example.patchwork.shell.attachments

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import org.example.patchwork.shell.R

/** The server's limits (`packages/shared/src/schemas.ts`), so a file it would refuse is not sent. */
const val MAX_FILE_BYTES = 10 * 1024 * 1024L
const val MAX_FILES_PER_POST = 5
private const val MAX_NAME = 255
internal const val PDF = "application/pdf"

/** What the first bytes say a file is, or null when the server does not take it. Its name does not count. */
fun contentType(bytes: ByteArray): String? {
    fun at(offset: Int, text: String) = bytes.size >= offset + text.length &&
        text.indices.all { bytes[offset + it] == text[it].code.toByte() }
    return when {
        at(0, "\u00ff\u00d8\u00ff") -> "image/jpeg"
        at(0, "\u0089PNG\r\n\u001a\n") -> "image/png"
        at(0, "GIF8") -> "image/gif"
        at(0, "RIFF") && at(8, "WEBP") -> "image/webp"
        at(0, "%PDF-") -> PDF
        else -> null
    }
}

/** Why a picked file was not taken. Carries no name, address or cause. */
class PickRefused(@StringRes val reason: Int) : Exception("File refused")

/**
 * A file the person picked. A picture is kept in memory without its [PictureNotes]. Of a PDF only the description
 * is kept, and [open] reads it again from where it is.
 */
class PickedFile private constructor(val name: String, val type: String, val size: Long, private val open: () -> InputStream) {
    override fun toString() = "PickedFile(redacted)"

    /** Streams the file. The server compares the length and type with what it was told before. */
    inner class Body : RequestBody() {
        /** The file could not be read, or is not the one that was picked any more. */
        var unreadable = false
            private set

        override fun contentType() = type.toMediaType()
        override fun contentLength() = size
        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            reading { open() }.use { input ->
                val buffer = ByteArray(64 * 1024)
                var sent = 0L
                while (true) {
                    val count = reading { input.read(buffer) }
                    if (count < 0) break
                    sent += count
                    if (sent > size) changed()
                    sink.write(buffer, 0, count)
                }
                if (sent != size) changed()
            }
        }

        private fun changed(): Nothing { unreadable = true; throw IOException("File changed") }

        // Another app provides the file and can fail in any way. Its message may name the file.
        private fun <T> reading(read: () -> T): T = try { read() } catch (stopped: InterruptedIOException) {
            throw stopped
        } catch (_: Exception) { unreadable = true; throw IOException("File unreadable") }
    }

    companion object {
        /**
         * Reads the file to learn its type and exact size, because apps that provide files often misstate both, and
         * takes the notes out of a picture.
         */
        fun inspect(name: String?, open: () -> InputStream): PickedFile {
            val read = ByteArrayOutputStream()
            try {
                open().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (read.size() <= MAX_FILE_BYTES) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        read.write(buffer, 0, count)
                    }
                }
            } catch (_: Exception) { throw PickRefused(R.string.attachments_unreadable) }
            val bytes = read.toByteArray()
            if (bytes.isEmpty()) throw PickRefused(R.string.attachments_empty_file)
            val type = contentType(bytes) ?: throw PickRefused(R.string.attachments_wrong_type)
            if (bytes.size > MAX_FILE_BYTES) throw PickRefused(R.string.attachments_too_large)
            // The server refuses control characters and longer names.
            val clean = name.orEmpty().filterNot { it < ' ' || it == '\u007f' }.trim().take(MAX_NAME).trim()
            if (type == PDF) return PickedFile(clean.ifEmpty { "file.pdf" }, type, bytes.size.toLong(), open)
            val picture = PictureNotes.removed(bytes, type) ?: throw PickRefused(R.string.attachments_unreadable)
            return PickedFile(clean.ifEmpty { "image" }, type, picture.size.toLong()) { picture.inputStream() }
        }
    }
}

/** Reads what the system picker returned. The grant it gives is temporary and is never extended. */
fun readPicked(resolver: ContentResolver, uri: Uri): PickedFile {
    val name = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }
    return PickedFile.inspect(name) { resolver.openInputStream(uri) ?: throw IOException("No content") }
}
