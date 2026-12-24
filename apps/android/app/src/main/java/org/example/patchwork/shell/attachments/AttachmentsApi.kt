package org.example.patchwork.shell.attachments

import androidx.annotation.StringRes
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.json.JSONException
import org.json.JSONObject

/** The purpose the server knows for files that belong to a request or offer. */
const val AID_POST = "aid-post"
/** The purpose of files that support an application for verification. They have no subject. */
const val VERIFICATION_EVIDENCE = "verification-evidence"
private const val FILE_UNREADABLE = "FILE_UNREADABLE"
// The server saves images again, and that copy can be larger than the upload.
private const val MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024L
private val ids = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

enum class FileStatus(@StringRes val label: Int) {
    NOT_UPLOADED(R.string.attachments_status_not_uploaded), EXPIRED(R.string.attachments_status_expired),
    WAITING(R.string.attachments_status_waiting), SCANNING(R.string.attachments_status_scanning),
    RETRY(R.string.attachments_status_retry), READY(R.string.attachments_status_ready),
    QUARANTINED(R.string.attachments_status_quarantined), REMOVING(R.string.attachments_status_removing),
    UNKNOWN(R.string.attachments_status_unknown);

    /** The server has the file's bytes. */
    val uploaded get() = this != NOT_UPLOADED && this != EXPIRED
}

/** The state of a file that was uploaded, from the server's word for it. */
internal fun fileStatus(sent: String) = when (sent) {
    "uploaded" -> FileStatus.WAITING
    "scanning" -> FileStatus.SCANNING
    "retry" -> FileStatus.RETRY
    "clean" -> FileStatus.READY
    "quarantined" -> FileStatus.QUARANTINED
    "deletion-pending", "deleted" -> FileStatus.REMOVING
    else -> FileStatus.UNKNOWN
}

class Attachment(val id: String, val name: String, val size: Long, val status: FileStatus) {
    override fun toString() = "Attachment(redacted)"
}

/** Permission to send one file once, within ten minutes. Memory only. */
class UploadGrant(val id: String, val token: String) {
    override fun toString() = "UploadGrant(redacted)"
}

/**
 * A member's private files. Every call blocks. The server has no repeat protection here: an upload
 * without an answer is settled by [list], and its [UploadGrant] works only once.
 */
class AttachmentsApi(private val api: MemberApi, private val now: () -> Instant = Instant::now) {
    fun list(purpose: String, subject: String?): List<Attachment> {
        val response = api.get("/attachments")
        return decode {
            val rows = response.getJSONArray("attachments")
            (0 until rows.length()).map { rows.getJSONObject(it) }
                .filter { it.getString("purpose") == purpose && (if (it.isNull("subjectRef")) null else it.getString("subjectRef")) == subject }
                .map(::attachment)
        }
    }

    fun authorize(file: PickedFile, purpose: String, subject: String?): UploadGrant {
        val response = change("POST", "/attachments/uploads", JSONObject().put("filename", file.name).put("declaredMime", file.type)
            .put("byteSize", file.size).put("purpose", purpose).put("subjectRef", subject ?: JSONObject.NULL))
        return decode {
            UploadGrant(attachment(response.getJSONObject("attachment")).id,
                response.getJSONObject("upload").getString("token").also { token -> require(token.all { it in '!'..'~' }) })
        }
    }

    /** Returns only when the server says it has the file. */
    fun upload(grant: UploadGrant, file: PickedFile) {
        val body = file.Body()
        val response = try {
            api.upload("/attachments/uploads/${grant.id}", mapOf("x-patchwork-upload-token" to grant.token), body)
        } catch (failure: MemberFailure) { throw if (body.unreadable) MemberFailure(FILE_UNREADABLE) else failure }
        decode { attachment(response.getJSONObject("attachment")).let { require(it.id == grant.id && it.status.uploaded) } }
    }

    /**
     * Asks for access now and uses it at once. Only the signature is taken from the address the server
     * names, so the session goes to the app's own server and nowhere else.
     */
    fun read(id: String): ByteArray {
        val response = change("POST", "/attachments/access", JSONObject().put("attachmentId", id))
        val access = decode {
            attachment(response.getJSONObject("attachment")).let { require(it.id == id && it.status == FileStatus.READY) }
            val url = response.getJSONObject("access").getString("url").toHttpUrl()
            require(url.encodedPath.endsWith("/attachments/content/$id"))
            listOf("expires", "signature").associateWith { requireNotNull(url.queryParameter(it)) }
        }
        return api.download("/attachments/content/$id", access, MAX_DOWNLOAD_BYTES)
    }

    fun delete(id: String) { change("DELETE", "/attachments/$id", JSONObject()) }

    private fun change(method: String, path: String, body: JSONObject) = api.send(method, path, body, UUID.randomUUID().toString())

    private fun attachment(json: JSONObject): Attachment {
        val sent = json.getString("status")
        val status = if (sent != "authorized") fileStatus(sent)
            else if (now().isBefore(Instant.parse(json.getString("uploadExpiresAt")))) FileStatus.NOT_UPLOADED else FileStatus.EXPIRED
        // The ID becomes part of an address.
        return Attachment(json.getString("id").also { require(ids.matches(it)) }, json.getString("filename"), json.getLong("byteSize"), status)
    }

    // The causes are dropped: their messages can quote the answer.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) { invalid() }
        catch (_: IllegalArgumentException) { invalid() } catch (_: DateTimeParseException) { invalid() }
    private fun invalid(): Nothing = throw MemberFailure("INVALID_RESPONSE", 200)
}

/** The server looked at the file and does not take it. */
internal val MemberFailure.rejectsFile get() = status == 413 || code in setOf("ATTACHMENT_CONTENT_MISMATCH",
    "INVALID_ATTACHMENT_UPLOAD", "ATTACHMENT_SIZE_INVALID", "ATTACHMENT_TOO_LARGE", "ATTACHMENT_LENGTH_MISMATCH")
internal val MemberFailure.fileUnreadable get() = code == FILE_UNREADABLE

@StringRes
internal fun attachmentFailureText(failure: MemberFailure): Int = when (failure.code) {
    "ATTACHMENT_SERVICE_UNAVAILABLE" -> R.string.attachments_unavailable
    "ATTACHMENT_QUOTA_EXCEEDED" -> R.string.attachments_quota
    "ATTACHMENT_SUBJECT_FORBIDDEN", "ATTACHMENT_SUBJECT_REQUIRED" -> R.string.attachments_post_closed
    "ATTACHMENT_UPLOAD_EXPIRED" -> R.string.attachments_upload_expired
    "ATTACHMENT_NOT_CLEAN" -> R.string.attachments_not_ready
    "ATTACHMENT_ACCESS_EXPIRED" -> R.string.attachments_access_expired
    "ATTACHMENT_ACCESS_FORBIDDEN", "ATTACHMENT_OWNER_REQUIRED" -> R.string.attachments_forbidden
    "ATTACHMENT_NOT_FOUND" -> R.string.attachments_gone
    FILE_UNREADABLE -> R.string.attachments_unreadable
    else -> if (failure.rejectsFile) R.string.attachments_rejected else memberFailureText(failure.code)
}
