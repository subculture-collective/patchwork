package org.example.patchwork.shell.stewardship

import java.time.Instant
import org.example.patchwork.shell.listing.text
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.OrganizationMember
import org.example.patchwork.shell.organizations.canAdminister
import org.json.JSONException
import org.json.JSONObject

/** A claim on a public listing. [evidence] is private, so this never prints it. */
class Claim(val id: String, val resourceUri: String, val organizationId: String, val organizationName: String,
    val applicantDid: String, val status: String, val evidence: String, val reason: String,
    /** The member is an owner or admin of the claiming organization. */
    val canEdit: Boolean = false) {
    override fun toString() = "Claim(redacted)"
}

data class Stewardship(val id: String, val organizationId: String, val resourceUri: String, val stewardDid: String,
    val status: String, val dueAt: String)

/** A listing published by a member of the organization, which can be given a steward. */
data class StewardedResource(val uri: String, val name: String, val stewarded: Boolean, val stewardshipStatus: String = "",
    val stewardDid: String = "")

/** Where a stewardship stands. A status this app does not know is [UNKNOWN] and allows nothing. */
enum class Standing { CURRENT, DUE, EXPIRED, REVOKED, UNKNOWN }

fun Stewardship.standing(now: Instant): Standing = when (status) {
    // The server marks a passed date in a periodic sweep, so the date counts before the status does.
    "active" -> runCatching { Instant.parse(dueAt) }.getOrNull()
        ?.let { if (it.isAfter(now)) Standing.CURRENT else Standing.DUE } ?: Standing.UNKNOWN
    "due" -> Standing.DUE
    "expired" -> Standing.EXPIRED
    "revoked" -> Standing.REVOKED
    else -> Standing.UNKNOWN
}

/** An approved claim lets an owner or admin edit the listing. The server also wants the organization verified. */
val Claim.mayEdit: Boolean get() = status == "approved" && canEdit

// These repeat the server's checks for each role. It still decides every request.
private val stewardRoles = setOf("owner", "admin", "steward")

/** Only these roles may read the organization's members' listings. */
val MyOrganization.canListResources: Boolean get() = role in stewardRoles

val OrganizationMember.canSteward: Boolean get() = role in stewardRoles

/** An owner or admin may reconfirm any of the organization's stewardships, a steward only their own. */
fun MyOrganization.canReconfirm(item: Stewardship, did: String): Boolean = item.organizationId == id &&
    item.status in setOf("active", "due", "expired") && (canAdminister || role == "steward" && item.stewardDid == did)

/** Claim and stewardship requests made as the signed-in member. Every call blocks. */
class StewardshipApi(private val api: MemberApi) {
    /** The claims [did] submitted. A reviewer is also sent other people's, which are dropped here. */
    fun claims(did: String): List<Claim> {
        val response = api.get("/organizations/resource-claims")
        return decode {
            response.rows("claims") {
                Claim(getString("claim_id"), getString("resource_uri"), getString("organization_id"),
                    getString("organization_name"), getString("applicant_did"), getString("status"),
                    getString("evidence"), text("decision_reason"), optBoolean("can_edit"))
            }
        }.filter { it.applicantDid == did }
    }

    fun submitClaim(resourceUri: String, organizationId: String, evidence: String, key: String) {
        val response = api.send("POST", "/organizations/resource-claims", JSONObject().put("resourceUri", resourceUri)
            .put("organizationId", organizationId).put("evidence", evidence), key)
        decode { response.getString("claimId") }
    }

    fun stewardships(organizationId: String): List<Stewardship> {
        val response = api.get("/organizations/stewardships", mapOf("organizationId" to organizationId))
        return decode {
            response.rows("stewardships") {
                Stewardship(getString("id"), getString("organizationId"), getString("resourceUri"),
                    getString("stewardDid"), getString("status"), getString("reconfirmDueAt"))
            }
        }
    }

    fun resources(organizationId: String): List<StewardedResource> {
        val response = api.get("/organizations/resources", mapOf("organizationId" to organizationId))
        return decode {
            response.rows("resources") {
                // A revoked stewardship means nobody looks after the listing any more.
                val stewardship = optJSONObject("stewardship")
                val status = stewardship?.getString("status").orEmpty()
                StewardedResource(getString("uri"), getString("name"), status.isNotEmpty() && status != "revoked", status,
                    stewardship?.getString("stewardDid").orEmpty())
            }
        }
    }

    fun reconfirm(organizationId: String, stewardshipId: String, key: String) {
        val response = api.send("POST", "/organizations/stewardships/reconfirm",
            JSONObject().put("organizationId", organizationId).put("stewardshipId", stewardshipId), key)
        decode { response.getJSONObject("stewardship").getString("id") }
    }

    fun assign(organizationId: String, resourceUri: String, stewardDid: String, key: String) {
        val response = api.send("POST", "/organizations/stewardships", JSONObject()
            .put("organizationId", organizationId).put("resourceUri", resourceUri).put("stewardDid", stewardDid), key)
        decode { response.getJSONObject("stewardship").getString("id") }
    }

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE")
    }

    private fun <T> JSONObject.rows(key: String, row: JSONObject.() -> T): List<T> {
        val rows = getJSONArray(key)
        return List(rows.length()) { rows.getJSONObject(it).row() }
    }
}
