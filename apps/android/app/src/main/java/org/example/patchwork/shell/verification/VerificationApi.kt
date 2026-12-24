package org.example.patchwork.shell.verification

import org.example.patchwork.shell.listing.text
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.canAdminister
import org.example.patchwork.shell.stewardship.StewardedResource
import org.example.patchwork.shell.stewardship.canListResources
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Who or what can be verified. [evidence] is the kind of evidence the web app names for each. */
enum class Subject(val wire: String, val evidence: String) {
    VOLUNTEER("volunteer", "identity"), ORGANIZATION("organization", "organization-registration"),
    RESOURCE("resource", "service-authorization");
}

/** An application by the member. [subject] is null for a kind this app does not know. */
class Application(val id: String, val subject: Subject?, val organizationId: String, val subjectRef: String, val status: String,
    val submittedAt: String, val expiresAt: String) {
    override fun toString() = "Application(redacted)"
}

/** [note] is what the reviewer answered. */
class Appeal(val applicationId: String, val status: String, val note: String) {
    override fun toString() = "Appeal(redacted)"
}

/** A request to show an exact address. The server also sends the address back, and the app leaves it there. */
class AddressRequest(val id: String, val organizationId: String, val resourceUri: String, val status: String, val reason: String,
    val expiresAt: String) {
    override fun toString() = "AddressRequest(redacted)"
}

/** Everything the server has on the member's own verification. */
class VerificationRecord(val applications: List<Application>, val appeals: List<Appeal>, val addresses: List<AddressRequest>)

/** An organization, or one of its listings when [resourceUri] is set. */
data class Scope(val organizationId: String = "", val resourceUri: String = "")

/** The exact address as typed. It never appears in text, and the app writes it nowhere. */
class ExactAddress(val street: String = "", val latitude: String = "", val longitude: String = "", val confidential: Boolean = false) {
    fun copy(street: String = this.street, latitude: String = this.latitude, longitude: String = this.longitude,
        confidential: Boolean = this.confidential) = ExactAddress(street, latitude, longitude, confidential)
    val latitudeValue get() = degrees(latitude, 90.0)
    val longitudeValue get() = degrees(longitude, 180.0)
    val complete get() = street.isNotBlank() && latitudeValue != null && longitudeValue != null
    override fun toString() = "ExactAddress(redacted)"

    private fun degrees(text: String, limit: Double): Double? =
        text.trim().replace(',', '.').takeIf { number.matches(it) }?.toDouble()?.takeIf { it in -limit..limit }

    private companion object { val number = Regex("-?\\d{1,3}(\\.\\d{1,15})?") }
}

private val openStatuses = setOf("pending", "under-review")
private val appealableStatuses = setOf("denied", "revoked", "expired")
private val renewableStatuses = setOf("approved", "expired")

// These repeat the server's rules. It still decides every request, and a status this app does not know allows nothing.
fun VerificationRecord.canAppeal(item: Application) = item.status in appealableStatuses &&
    appeals.none { it.applicationId == item.id && it.status in openStatuses }

/** A year's approval is renewed with a new application, and there can be one open application for each subject. */
fun VerificationRecord.canRenew(item: Application) = item.status in renewableStatuses && item.subject != null &&
    applications.none { it.subject == item.subject && it.subjectRef == item.subjectRef && it.status in openStatuses }

fun MyOrganization.canApplyFor(subject: Subject) = when (subject) {
    Subject.VOLUNTEER -> false
    Subject.ORGANIZATION -> canAdminister
    Subject.RESOURCE -> canListResources
}

/** Someone with the steward role acts only for the listings given to them. */
fun MyOrganization.canActFor(resource: StewardedResource, did: String) = resource.stewardshipStatus == "active" &&
    (canAdminister || canListResources && resource.stewardDid == did)

/** The member's own verification requests. Every call blocks. */
class VerificationApi(private val api: MemberApi) {
    fun mine(did: String): VerificationRecord {
        val response = api.get("/verification/mine")
        return decode {
            VerificationRecord(
                response.rows("applications") {
                    getString("applicantDid") to Application(getString("id"),
                        getString("subjectType").let { type -> Subject.entries.find { it.wire == type } }, text("organizationId"),
                        getString("subjectRef"), getString("status"), getString("submittedAt"), text("expiresAt"))
                }.filter { it.first == did }.map { it.second },
                response.rows("appeals") { Appeal(getString("applicationId"), getString("status"), text("resolutionNote")) },
                response.rows("exactAddressRequests") {
                    getString("applicantDid") to AddressRequest(getString("id"), getString("organizationId"), getString("resourceUri"),
                        getString("status"), text("decisionReason"), text("approvalExpiresAt"))
                }.filter { it.first == did }.map { it.second })
        }
    }

    fun apply(subject: Subject, scope: Scope, label: String, issuer: String, attachmentId: String?, notes: String, key: String) {
        val body = JSONObject().put("subjectType", subject.wire)
        if (subject != Subject.VOLUNTEER) body.put("organizationId", scope.organizationId)
        if (subject == Subject.RESOURCE) body.put("resourceUri", scope.resourceUri)
        body.put("evidence", JSONArray().put(JSONObject().put("kind", subject.evidence).put("label", label)
            .put("issuer", issuer.ifEmpty { JSONObject.NULL }).put("issuedAt", JSONObject.NULL)
            .put("attachmentId", attachmentId ?: JSONObject.NULL).put("privateNotes", notes.ifEmpty { JSONObject.NULL })))
        create("/verification/applications", "application", body, key)
    }

    fun appeal(applicationId: String, reason: String, key: String) {
        create("/verification/appeals", "appeal", JSONObject().put("applicationId", applicationId).put("reason", reason), key)
    }

    /** Returns the status the request got: the server sets a confidential facility aside at once. */
    fun requestAddress(scope: Scope, address: ExactAddress, key: String): String =
        create("/verification/exact-address/requests", "request", JSONObject().put("organizationId", scope.organizationId)
            .put("resourceUri", scope.resourceUri).put("streetAddress", address.street.trim())
            .put("latitude", address.latitudeValue).put("longitude", address.longitudeValue)
            .put("confidentialFacility", address.confidential), key)

    private fun create(path: String, name: String, body: JSONObject, key: String): String {
        val response = api.send("POST", path, body, key)
        return decode { response.getJSONObject(name).run { getString("id"); getString("status") } }
    }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE") }

    private fun <T> JSONObject.rows(key: String, row: JSONObject.() -> T): List<T> {
        val rows = getJSONArray(key)
        return List(rows.length()) { rows.getJSONObject(it).row() }
    }
}
