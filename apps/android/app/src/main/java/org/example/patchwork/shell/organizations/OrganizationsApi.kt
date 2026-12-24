package org.example.patchwork.shell.organizations

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

/** The public facts about an organization, and nothing else the server might send with them. */
data class OrganizationProfileInfo(val name: String, val description: String, val origin: String,
    val sourceUrl: String, val verifiedAt: String, val nonEndorsement: String)

data class MyOrganization(val id: String, val profile: OrganizationProfileInfo, val role: String)

data class OrganizationMember(val did: String, val role: String)

/** An account found by its handle, to invite. */
data class Account(val did: String, val handle: String?)

private const val OWNER = "owner"
private const val ADMIN = "admin"

/** The roles someone can be invited with. */
val invitationRoles = listOf(ADMIN, "steward", "member")

// The server sends roles, not permissions. These repeat what the web screen allows for each role,
// and a role this app does not know allows nothing.
val MyOrganization.canAdminister: Boolean get() = role == OWNER || role == ADMIN

fun MyOrganization.canManage(member: OrganizationMember): Boolean =
    canAdminister && member.role in invitationRoles && (role == OWNER || member.role != ADMIN)

/** Only an owner may make someone an admin; the server refuses it from an admin. */
val MyOrganization.assignableRoles: List<String> get() =
    if (role == OWNER) invitationRoles else invitationRoles - ADMIN

/** Organization requests made as the signed-in member. Every call blocks. */
class OrganizationsApi(private val api: MemberApi) {
    fun mine(): List<MyOrganization> {
        val response = api.get("/organizations/mine")
        return decode {
            response.rows("organizations") {
                val provenance = optJSONObject("provenance")
                MyOrganization(getString("id"), OrganizationProfileInfo(getString("name"), getString("description"),
                    getString("origin"), provenance?.getString("sourceUrl").orEmpty(),
                    provenance?.getString("lastVerifiedAt").orEmpty(), getString("nonEndorsementLabel")),
                    getJSONObject("membership").getString("role"))
            }
        }
    }

    fun members(organizationId: String): List<OrganizationMember> {
        val response = api.get("/organizations/members", mapOf("organizationId" to organizationId))
        return decode { response.rows("members") { OrganizationMember(getString("memberDid"), getString("role")) } }
    }

    /** Verified handles by account. An account without one is left out. */
    fun handles(dids: List<String>): Map<String, String> = dids.chunked(50).flatMap { batch ->
        val response = api.get("/identity/handles", mapOf("dids" to batch.joinToString(",")))
        decode { response.getJSONObject("handles").let { found -> found.keys().asSequence().map { it to found.getString(it) }.toList() } }
    }.toMap()

    fun resolve(identifier: String): Account {
        val response = api.get("/identity/resolve", mapOf("q" to identifier))
        return decode {
            val identity = response.getJSONObject("identity")
            Account(identity.getString("did"), identity.optString("handle").ifEmpty { null })
        }
    }

    /** Returns the new organization's id. */
    fun create(name: String, description: String, key: String): String {
        val response = api.send("POST", "/organizations",
            JSONObject().put("name", name).put("description", description), key)
        return decode { response.getJSONObject("organization").getString("id") }
    }

    /** Returns the one-time invitation code. It works like a password. */
    fun invite(organizationId: String, did: String, role: String, key: String): String {
        val response = api.send("POST", "/organizations/invitations",
            JSONObject().put("organizationId", organizationId).put("inviteeDid", did).put("role", role), key)
        return decode { response.getString("token") }
    }

    /** Returns the id of the organization joined. */
    fun accept(token: String, key: String): String {
        val response = api.send("POST", "/organization-invitations/accept", JSONObject().put("token", token), key)
        return decode { response.getString("organizationId") }
    }

    fun changeRole(organizationId: String, did: String, role: String, key: String) {
        api.send("PUT", "/organizations/members/role",
            JSONObject().put("organizationId", organizationId).put("memberDid", did).put("role", role), key)
    }

    fun remove(organizationId: String, did: String, key: String) {
        api.send("DELETE", "/organizations/members",
            JSONObject().put("organizationId", organizationId).put("memberDid", did), key)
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
