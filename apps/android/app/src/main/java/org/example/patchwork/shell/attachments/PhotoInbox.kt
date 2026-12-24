package org.example.patchwork.shell.attachments

import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContract
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import org.example.patchwork.shell.R

/**
 * Where the camera app leaves one photo, because it can only hand over a full photo as a file. The file is in
 * a [folder] of this app that is never backed up, and only from [open] to the first [take] or [clear].
 */
class PhotoInbox(private val folder: File) {
    private var expected: String? = null

    /** Makes room for one photo and returns the name it may be written to. An earlier one is deleted. */
    @Synchronized fun open(): String {
        clear()
        folder.mkdirs()
        return "${UUID.randomUUID()}.jpg".also { expected = it }
    }

    /** Gives the expected photo's file to [use]. No other name leads anywhere, and neither does a late one. */
    @Synchronized fun <T> file(name: String?, use: (File) -> T): T {
        if (name == null || name != expected) throw FileNotFoundException("No photo expected")
        return use(File(folder, name))
    }

    /** Reads the photo into memory and deletes the file, also when it cannot be used. */
    @Synchronized fun take(): PickedFile = try {
        val file = file(expected) { it }
        // One byte over the limit is enough to refuse a photo.
        val bytes = file.inputStream().use { input ->
            val buffer = ByteArray(minOf(file.length(), MAX_FILE_BYTES + 1).toInt())
            var size = 0
            while (size < buffer.size) size += input.read(buffer, size, buffer.size - size).also { check(it >= 0) }
            buffer
        }
        // The server keeps this name. It says when the photo was taken and nothing else.
        PickedFile.inspect("photo-${LocalDateTime.now().format(names)}.jpg") { bytes.inputStream() }
    } catch (refused: PickRefused) { throw refused } catch (_: Exception) {
        throw PickRefused(R.string.attachments_unreadable)
    } finally { clear() }

    @Synchronized fun clear() {
        expected = null
        folder.deleteRecursively()
    }

    companion object {
        private val names = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss", Locale.ROOT)
        private var shared: PhotoInbox? = null

        /** One for the whole app, so the camera writes to the inbox the screen reads. */
        @Synchronized fun of(context: Context): PhotoInbox =
            shared ?: PhotoInbox(File(context.applicationContext.noBackupFilesDir, "camera")).also { shared = it }
    }
}

/**
 * The only way into [PhotoInbox] from outside. Not exported: the camera app gets access to one address, for one
 * photo. Android makes this object whenever the app's process starts, before any screen, so what a crash left is
 * deleted here.
 */
class PhotoProvider : ContentProvider() {
    private val inbox get() = PhotoInbox.of(checkNotNull(context))

    override fun onCreate(): Boolean { inbox.clear(); return true }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        inbox.file(uri.pathSegments.singleOrNull()) { ParcelFileDescriptor.open(it, ParcelFileDescriptor.parseMode(mode)) }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, arguments: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, arguments: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<String>?) = 0
}

internal fun photoFolder(context: Context): Uri = Uri.parse("content://${context.packageName}.photos")

/** Asks the phone's camera app for one photo at an address. The app needs no camera permission for this. */
internal class TakePhoto : ActivityResultContract<Uri, Boolean>() {
    override fun createIntent(context: Context, input: Uri): Intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        .putExtra(MediaStore.EXTRA_OUTPUT, input)
        .apply { clipData = ClipData.newRawUri(null, input) }
        .addFlags(ACCESS)

    override fun parseResult(resultCode: Int, intent: Intent?) = resultCode == Activity.RESULT_OK

    companion object {
        const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
