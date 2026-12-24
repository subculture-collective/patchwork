package org.example.patchwork.shell.privacy

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import org.example.patchwork.shell.auth.CLOSURE_UNCONFIRMED
import org.example.patchwork.shell.auth.Closure
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject

/**
 * The two ways to close an account. The server removes the same data for both. Deleting also needs a
 * sign-in from the last five minutes. [notice] is the sign-in message once the server confirms.
 */
enum class CloseAccount(val path: String, val notice: String) {
    DEACTIVATE("/account/deactivate", "CLOSED_DEACTIVATED"),
    DELETE("/account/delete", "CLOSED_DELETED");

    fun body(): JSONObject = JSONObject().apply { if (this@CloseAccount == DELETE) put("confirmDeletion", true) }
}

/** True when [code] is the sign-in message of an account that is closed or may be. */
fun closesAccount(code: String?): Boolean =
    code == CLOSURE_UNCONFIRMED || CloseAccount.entries.any { it.notice == code }

const val STEP_UP = "ACCOUNT_DELETION_STEP_UP_REQUIRED"

/** [code] says why the account was not closed. It is null when the server confirmed or nothing is known. */
class CloseAnswer(val closure: Closure, val code: String? = null)

/** Only an answer that names its reason counts as a refusal. Anything unclear may have closed the account. */
fun requestClose(api: MemberApi, action: CloseAccount, key: String): CloseAnswer = try {
    val closed = api.send("POST", action.path, action.body(), key).optString("status") == "deactivated"
    CloseAnswer(if (closed) Closure.CONFIRMED else Closure.UNANSWERED)
} catch (failure: MemberFailure) {
    val named = failure.code !in setOf("REQUEST_FAILED", "INVALID_RESPONSE", "OFFLINE")
    when {
        named && failure.code != STEP_UP && failure.status == 401 -> CloseAnswer(Closure.SESSION_ENDED, failure.code)
        named && (failure.status in 400..499 || failure.code == "MAINTENANCE_MODE_ACTIVE") ->
            CloseAnswer(Closure.REFUSED, failure.code)
        else -> CloseAnswer(Closure.UNANSWERED)
    }
}

/** The file the person chose for their export. */
interface ExportFile {
    fun write(content: ByteArray)
    /** Takes back an export that did not finish. False when something may be left in the file. */
    fun discard(): Boolean
}

/** [failure] is null when the whole export is in the file. [leftover] is true when an unfinished file may remain. */
data class ExportResult(val failure: String? = null, val leftover: Boolean = false)

/**
 * Reads the export of [did] and writes it to [file] and nowhere else. [wanted] turns false when the
 * person signs out. An export that nobody waits for is taken back.
 */
fun saveExport(api: MemberApi, did: String, file: ExportFile, wanted: () -> Boolean): ExportResult {
    val failure = try {
        val content = api.download("/account/export")
        checkExport(content, did)
        if (wanted()) file.write(content)
        if (wanted()) return ExportResult()
        EXPORT_INTERRUPTED
    } catch (failure: MemberFailure) { failure.code } catch (_: Exception) { EXPORT_NOT_WRITTEN }
    return ExportResult(failure, leftover = !file.discard())
}

const val EXPORT_INTERRUPTED = "EXPORT_INTERRUPTED"
const val EXPORT_NOT_WRITTEN = "EXPORT_NOT_WRITTEN"

/** A sign-in page, a cut-off answer or someone else's data must not be saved as this person's export. */
private fun checkExport(content: ByteArray, did: String) {
    val valid = try {
        val export = JSONObject(String(content, Charsets.UTF_8))
        export.getString("formatVersion")
        export.getJSONObject("data")
        export.getJSONObject("subject").getString("did") == did
    } catch (_: Exception) { false }
    if (!valid) throw MemberFailure("INVALID_RESPONSE")
}

/** A document made by the system's file picker. This app can write to this one document only. */
class PickedDocument(private val resolver: ContentResolver, private val uri: Uri) : ExportFile {
    private var started = false

    override fun write(content: ByteArray) {
        started = true
        (resolver.openOutputStream(uri, "wt") ?: throw IOException()).use { it.write(content) }
    }

    override fun discard(): Boolean = try {
        // The person may have picked a file that already held something. Until this app writes, that is theirs.
        val size = if (started) 0 else resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
        size > 0 || (size == 0L && remove())
    } catch (_: Exception) { false }

    private fun remove(): Boolean {
        val deleted = try { DocumentsContract.deleteDocument(resolver, uri) } catch (_: Exception) { false }
        // Some places cannot delete. Emptying the file at least takes the private data back.
        if (!deleted) resolver.openOutputStream(uri, "wt")?.close()
        return deleted
    }
}
