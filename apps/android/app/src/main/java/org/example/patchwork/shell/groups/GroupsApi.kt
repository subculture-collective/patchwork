package org.example.patchwork.shell.groups

import java.net.URI
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Roles and statuses stay as the server sent them, so an unfamiliar one is never read as a known one.
data class GroupRoom(val id: String, val name: String, val status: String, val linked: Boolean)
data class GroupPerson(val did: String, val role: String)
data class Group(val id: String, val name: String, val description: String, val purpose: String,
    val status: String, val role: String, val rooms: List<GroupRoom>, val members: List<GroupPerson>) {
    val canLeave get() = status == "active" && (role == "member" || role == "moderator")
    /** Closing the group is the owner's alone. */
    val canClose get() = status == "active" && role == "owner"

    // These repeat what the server allows for the role it gave. A role this app does not know allows nothing.
    val canModerate get() = status == "active" && (role == "owner" || role == "moderator")
    /** The roles this member can invite someone with. Only an owner may invite a moderator. */
    val invitableRoles get() = if (role == "owner") listOf("member", "moderator") else listOf("member")
    fun canRemove(person: GroupPerson) =
        canModerate && (person.role == "member" || (role == "owner" && person.role == "moderator"))
    /** Changing a role and giving the group away are the owner's alone. */
    fun canManage(person: GroupPerson) =
        status == "active" && role == "owner" && (person.role == "member" || person.role == "moderator")
}
data class Invitation(val id: String, val groupName: String, val invitedBy: String, val role: String, val expiresAt: String)
data class Application(val id: String, val groupId: String, val groupName: String, val introduction: String?,
    val status: String, val expiresAt: String, val conversationId: String? = null)
data class PublicGroup(val id: String, val name: String, val purpose: String, val description: String, val memberCount: Int)
/** An invitation this group has sent that nobody has answered yet. */
data class OutgoingInvitation(val id: String, val groupId: String, val inviteeDid: String, val role: String, val expiresAt: String)
/** Someone else's request to join, which the server says this member may decide. */
data class JoinRequest(val id: String, val groupId: String, val requesterDid: String, val introduction: String?, val expiresAt: String,
    val conversationId: String? = null) {
    // The introduction is private, so it must not reach a log through this object.
    override fun toString() = "JoinRequest(redacted)"
}
data class Memberships(val groups: List<Group>, val invitations: List<Invitation>, val outgoing: List<OutgoingInvitation>)
data class JoinRequests(val own: List<Application>, val toDecide: List<JoinRequest>)
/** A request the server says this member may link to a group or room. */
data class LinkableRequest(val uri: String, val title: String?, val role: String)
/** What is being written for a new group. [link] is empty or one of the listed requests. */
data class GroupForm(val name: String = "", val description: String = "", val purpose: String = "",
    val visibility: String = "private", val link: String = "") {
    val complete get() = name.isNotBlank() && purpose.isNotBlank()
}
data class RoomForm(val name: String = "", val link: String = "")
data class MyGroups(val groups: List<Group>, val invitations: List<Invitation>, val applications: List<Application>,
    val outgoing: List<OutgoingInvitation> = emptyList(), val requests: List<JoinRequest> = emptyList())

/** Group requests made as the signed-in member. Every call blocks, so make it off the UI thread. */
class GroupsApi(private val api: MemberApi, private val did: String) {
    // Finding accounts by handle is the same as on the organizations screen.
    private val accounts = OrganizationsApi(api)

    fun memberships(): Memberships {
        val body = api.get("/groups")
        return decode {
            Memberships(body.getJSONArray("groups").map { group ->
                Group(group.getString("id"), group.getString("name"), group.getString("description"),
                    group.getString("purpose"), group.getString("status"), group.getString("actorRole"),
                    group.getJSONArray("rooms").map {
                        GroupRoom(it.getString("id"), it.getString("name"), it.getString("status"), !it.isNull("linkedRequestUri"))
                    },
                    group.getJSONArray("members").map { GroupPerson(it.getString("did"), it.getString("role")) })
            }, body.getJSONArray("invitations").map {
                Invitation(it.getString("id"), it.getString("groupName"), it.getString("invitedByDid"),
                    it.getString("role"), it.getString("expiresAt"))
            }, body.getJSONArray("outgoingInvitations").map {
                OutgoingInvitation(it.getString("id"), it.getString("groupId"), it.getString("inviteeDid"),
                    it.getString("role"), it.getString("expiresAt"))
            })
        }
    }

    fun joinRequests(): JoinRequests {
        val body = api.get("/groups/join-requests")
        return decode {
            val (own, others) = body.getJSONArray("requests").map { it }.partition { it.getString("requesterDid") == did }
            JoinRequests(own.map {
                Application(it.getString("id"), it.getString("groupId"), it.getString("groupName"),
                    it.text("introduction"), it.getString("status"), it.getString("expiresAt"), it.text("conversationId"))
            // Someone else's request is read only if the server says this member may decide it.
            }, others.filter { it.getBoolean("canDecide") && it.getString("status") == "pending" }.map {
                JoinRequest(it.getString("id"), it.getString("groupId"), it.getString("requesterDid"),
                    it.text("introduction"), it.getString("expiresAt"), it.text("conversationId"))
            })
        }
    }

    private fun JSONObject.text(name: String) = if (isNull(name)) null else getString(name)

    /** Verified handles of other people. An account without one is left out. */
    fun handles(dids: List<String>): Map<String, String> = accounts.handles(dids.distinct() - did)
    fun resolve(identifier: String) = accounts.resolve(identifier)

    fun publicGroup(id: String): PublicGroup {
        val body = api.get("/groups/details", mapOf("groupId" to id))
        return decode {
            body.getJSONObject("group").let {
                PublicGroup(it.getString("id"), it.getString("name"), it.getString("purpose"),
                    it.getString("description"), it.getInt("memberCount"))
            }
        }
    }

    /** Returns the one-time invitation token. It works like a password. */
    fun invite(groupId: String, inviteeDid: String, role: String, key: String): String {
        val body = api.send("POST", "/groups/invitations",
            JSONObject().put("groupId", groupId).put("inviteeDid", inviteeDid).put("role", role), key)
        return decode { body.getJSONObject("invitation").getString("token") }
    }

    // Other changes ignore the response: the screen reads the server again afterwards.
    fun leave(groupId: String, key: String) = change("/groups/departures", JSONObject().put("groupId", groupId), key)
    fun respond(token: String, accept: Boolean, key: String) = change("/groups/invitation-responses",
        JSONObject().put("token", token).put("action", if (accept) "accept" else "reject"), key)
    fun apply(groupId: String, introduction: String, key: String) = change("/groups/join-requests",
        JSONObject().put("groupId", groupId).put("introduction", introduction), key)
    fun withdraw(groupId: String, requestId: String, key: String) = change("/groups/join-decisions",
        JSONObject().put("groupId", groupId).put("requestId", requestId).put("action", "withdraw"), key)

    fun revoke(groupId: String, invitationId: String, key: String) = change("/groups/invitation-revocations",
        JSONObject().put("groupId", groupId).put("invitationId", invitationId), key)
    fun decide(groupId: String, requestId: String, approve: Boolean, key: String) = change("/groups/join-decisions",
        JSONObject().put("groupId", groupId).put("requestId", requestId).put("action", if (approve) "approve" else "decline"), key)
    fun remove(groupId: String, memberDid: String, key: String) = change("/groups/member-removals",
        JSONObject().put("groupId", groupId).put("memberDid", memberDid), key)
    fun changeRole(groupId: String, memberDid: String, role: String, key: String) = change("/groups/role-changes",
        JSONObject().put("groupId", groupId).put("memberDid", memberDid).put("role", role), key)
    fun transfer(groupId: String, memberDid: String, key: String) = change("/groups/ownership-transfers",
        JSONObject().put("groupId", groupId).put("memberDid", memberDid), key)

    fun linkableRequests(): List<LinkableRequest> {
        val body = api.get("/groups/linkable-requests")
        return decode {
            body.getJSONArray("requests").map {
                LinkableRequest(it.getString("uri"), if (it.isNull("title")) null else it.getString("title"), it.getString("role"))
            }
        }
    }

    fun createGroup(form: GroupForm, key: String) = change("/groups", JSONObject().put("name", form.name.trim())
        .put("description", form.description.trim()).put("purpose", form.purpose.trim()).put("visibility", form.visibility)
        .linked(form.link), key)
    fun createRoom(groupId: String, form: RoomForm, key: String) = change("/groups/rooms",
        JSONObject().put("groupId", groupId).put("name", form.name.trim()).linked(form.link), key)
    fun closeRoom(groupId: String, roomId: String, key: String) = change("/groups/room-closures",
        JSONObject().put("groupId", groupId).put("roomId", roomId), key)
    fun close(groupId: String, key: String) = change("/groups/closures", JSONObject().put("groupId", groupId), key)

    private fun JSONObject.linked(uri: String) = apply { if (uri.isNotEmpty()) put("linkedRequestUri", uri) }

    private fun change(path: String, body: JSONObject, key: String) { api.send("POST", path, body, key) }

    // The parser's message can quote the response, so it is not kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) { throw MemberFailure("INVALID_RESPONSE") }

    private fun <T> JSONArray.map(read: (JSONObject) -> T): List<T> = (0 until length()).map { read(getJSONObject(it)) }
}

private val uuid = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")

/** The group ID in what a member pasted: an ID, or the web app's shared link, `…/groups?group=<id>`. */
fun sharedGroupId(input: String): String? {
    val text = input.trim()
    val id = if (uuid.matches(text)) text else {
        val link = runCatching { URI(text) }.getOrNull()?.takeIf { it.path?.trimEnd('/')?.endsWith("/groups") == true }
        link?.rawQuery?.split('&')?.firstOrNull { it.startsWith("group=") }?.removePrefix("group=")
    }
    return id?.takeIf(uuid::matches)?.lowercase()
}

/** The web app's short form of an account ID, for example did:plc:abcd…wxyz. */
fun shortDid(did: String): String {
    val (prefix, id) = Regex("(did:[a-z]+:)(.+)").matchEntire(did)?.destructured ?: return did
    return if (id.length > 12) "$prefix${id.take(4)}…${id.takeLast(4)}" else did
}
