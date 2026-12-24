package org.example.patchwork.shell.listingreview

import org.example.patchwork.shell.attachments.FileStatus
import org.example.patchwork.shell.attachments.fileStatus
import org.example.patchwork.shell.moderation.Wire
import org.example.patchwork.shell.moderation.read
import org.example.patchwork.shell.verification.Subject
import org.json.JSONArray
import org.json.JSONObject

enum class ApplicationStatus(override val wire: String) : Wire {
    PENDING("pending"), UNDER_REVIEW("under-review"), APPROVED("approved"), UNKNOWN("")
}
enum class AppealStatus(override val wire: String) : Wire { PENDING("pending"), UNDER_REVIEW("under-review"), UNKNOWN("") }
enum class AddressStatus(override val wire: String) : Wire { PENDING("pending"), QUARANTINED("quarantined"), UNKNOWN("") }
enum class EvidenceKind(override val wire: String) : Wire {
    IDENTITY("identity"), REGISTRATION("organization-registration"), AUTHORIZATION("service-authorization"),
    COMMUNITY("community-reference"), TRAINING("training"), OTHER("other"), UNKNOWN("")
}

/** A decision here. [leads] is the state the server answers with when it recorded it. */
sealed interface EvidenceChoice : Choice { val leads: String }
enum class ApplicationChoice(override val wire: String, override val leads: String) : EvidenceChoice {
    APPROVE("approve", "approved"), DENY("deny", "denied"), RENEW("renew", "approved"), REVOKE("revoke", "revoked")
}
enum class AppealChoice(override val wire: String) : EvidenceChoice {
    UPHOLD("upheld"), DENY("denied");
    override val leads get() = wire
}
enum class AddressChoice(override val wire: String, override val leads: String) : EvidenceChoice {
    APPROVE("approve", "approved"), REJECT("reject", "rejected")
}
enum class FileChoice(override val wire: String, override val leads: String) : EvidenceChoice {
    QUARANTINE("quarantine", "quarantined"), RESCAN("release-for-rescan", "retry"), DELETE("delete", "deletion-pending")
}

/** Something about a person's private evidence. [applicant] should not decide it. */
sealed interface EvidenceItem : Item { val applicant: String }

/** [sent] is the state in the server's own word, which a decision about the file has to repeat. */
data class FileItem(override val id: String, val application: String, override val applicant: String, val label: String,
    val sent: String) : EvidenceItem {
    override val version get() = sent
    val status get() = fileStatus(sent)
    override fun toString() = "FileItem(redacted)"
}

data class Evidence(val kind: EvidenceKind, val label: String, val issuer: String?, val issuedOn: String?, val notes: String?,
    val file: FileItem?) {
    override fun toString() = "Evidence(redacted)"
}

/** [about] is the organization's ID, the listing's address or, for a volunteer, the applicant. */
data class ApplicationItem(override val id: String, override val applicant: String, val subject: Subject?, val about: String,
    val status: ApplicationStatus, val submittedAt: String, val expiresAt: String?, override val version: String,
    val evidence: List<Evidence>) : EvidenceItem {
    override fun toString() = "ApplicationItem(redacted)"
}

/** The server sends only what the applicant wrote, not what was decided before or the evidence. */
data class AppealItem(override val id: String, val application: String, override val applicant: String, val reason: String,
    val status: AppealStatus, val submittedAt: String) : EvidenceItem {
    override val version get() = status
    override fun toString() = "AppealItem(redacted)"
}

data class ExactAddress(val street: String, val latitude: Double, val longitude: Double) {
    override fun toString() = "ExactAddress(redacted)"
}

/** [address] is there only in the open request. */
data class AddressItem(override val id: String, override val applicant: String, val listing: String, val confidential: Boolean,
    val status: AddressStatus, val submittedAt: String, override val version: String, val address: ExactAddress?) : EvidenceItem {
    override fun toString() = "AddressItem(redacted)"
}

internal fun EvidenceItem.possible(): List<EvidenceChoice> = when (this) {
    is ApplicationItem -> when {
        subject == null || status == ApplicationStatus.UNKNOWN -> emptyList()
        status == ApplicationStatus.APPROVED -> listOf(ApplicationChoice.RENEW, ApplicationChoice.REVOKE)
        else -> listOf(ApplicationChoice.APPROVE, ApplicationChoice.DENY)
    }
    is AppealItem -> if (status == AppealStatus.UNKNOWN) emptyList() else AppealChoice.entries
    is AddressItem -> when {
        status == AddressStatus.UNKNOWN -> emptyList()
        // The server never publishes the address of a confidential place.
        confidential -> listOf(AddressChoice.REJECT)
        else -> AddressChoice.entries
    }
    is FileItem -> when (status) {
        FileStatus.READY -> FileChoice.entries
        FileStatus.QUARANTINED -> listOf(FileChoice.RESCAN, FileChoice.DELETE)
        // The scan runs without being asked.
        FileStatus.WAITING, FileStatus.SCANNING, FileStatus.RETRY -> listOf(FileChoice.QUARANTINE, FileChoice.DELETE)
        else -> emptyList()
    }
}

/** What the server is asked to do, and to which path. */
internal fun EvidenceItem.request(choice: Choice, reason: String): Pair<String, JSONObject> = when (this) {
    is ApplicationItem -> "/verification/decisions" to JSONObject().put("applicationId", id).put("action", choice.wire)
        .put("reason", reason).put("expectedUpdatedAt", version)
    is AppealItem -> "/verification/appeal-decisions" to JSONObject().put("appealId", id).put("decision", choice.wire)
        .put("resolutionNote", reason)
    is AddressItem -> "/verification/exact-address/decisions" to JSONObject().put("requestId", id).put("decision", choice.wire)
        .put("reason", reason).put("expectedUpdatedAt", version)
    is FileItem -> "/attachments/review" to JSONObject().put("attachmentId", id).put("action", choice.wire).put("reason", reason)
        .put("expectedStatus", sent)
}

/** The state in the server's answer to a decision about this. */
internal fun EvidenceItem.stateIn(answer: JSONObject): String = when (this) {
    is ApplicationItem -> answer.getJSONObject("application")
    is AppealItem -> answer.getJSONObject("appeal")
    is AddressItem -> answer.getJSONObject("request")
    is FileItem -> answer
}.getString("status")

internal fun applicationItems(queue: JSONObject): List<ApplicationItem> {
    val evidence = queue.getJSONArray("evidence").objects().groupBy { it.getString("applicationId") }
    return queue.getJSONArray("applications").objects().map { row ->
        val (id, applicant) = row.getString("id") to row.getString("applicantDid")
        ApplicationItem(id, applicant, Subject.entries.find { it.wire == row.getString("subjectType") }, row.getString("subjectRef"),
            read(row.getString("status")), row.getString("submittedAt"), row.text("expiresAt"), row.getString("updatedAt"),
            evidence[id].orEmpty().map { piece ->
                val label = piece.getString("label")
                Evidence(read(piece.getString("kind")), label, piece.text("issuer"), piece.text("issuedAt"), piece.text("privateNotes"),
                    piece.optJSONObject("attachment")?.let { FileItem(it.getString("id"), id, applicant, label, it.text("status").orEmpty()) })
            })
    }
}

internal fun appealItem(row: JSONObject) = AppealItem(row.getString("id"), row.getString("applicationId"), row.getString("applicantDid"),
    row.getString("reason"), read(row.getString("status")), row.getString("submittedAt"))

internal fun addressItem(row: JSONObject, withAddress: Boolean) = AddressItem(row.getString("id"), row.getString("applicantDid"),
    row.getString("resourceUri"), row.getBoolean("confidentialFacility"), read(row.getString("status")), row.getString("requestedAt"),
    row.getString("updatedAt"),
    if (withAddress) ExactAddress(row.getString("streetAddress"), row.getDouble("latitude"), row.getDouble("longitude")) else null)

internal fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

private fun JSONObject.text(key: String) = if (isNull(key)) null else getString(key)
