package org.example.patchwork.shell.groups

import java.net.URI
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Roles and statuses stay as the server sent them, so an unfamiliar one is never read as a known one.
data class GroupRoom(val id: String, val name: String, val status: String, val linked: Boolean)
data class GroupPerson(val did: String, val role: String)
data class Group(val id: String, val name: String, val description: String, val purpose: String,
    val status: String, val role: String, val rooms: List<GroupRoom>, val members: List<GroupPerson>) {
    val canLeave get() = status == "active" && (role == "member" || role == "moderator")
}
data class Invitation(val id: String, val groupName: String, val invitedBy: String, val role: String, val expiresAt: String)
data class Application(val id: String, val groupId: String, val groupName: String, val introduction: String?,
    val status: String, val expiresAt: String)
data class PublicGroup(val id: String, val name: String, val purpose: String, val description: String, val memberCount: Int)
data class MyGroups(val groups: List<Group>, val invitations: List<Invitation>, val applications: List<Application>)

/** The group requests an ordinary member makes. Every call blocks, so make it off the UI thread. */
class GroupsApi(private val api: MemberApi, private val did: String) {
    fun memberships(): Pair<List<Group>, List<Invitation>> {
        val body = api.get("/groups")
        return decode {
            body.getJSONArray("groups").map { group ->
                Group(group.getString("id"), group.getString("name"), group.getString("description"),
                    group.getString("purpose"), group.getString("status"), group.getString("actorRole"),
                    group.getJSONArray("rooms").map {
                        GroupRoom(it.getString("id"), it.getString("name"), it.getString("status"), !it.isNull("linkedRequestUri"))
                    },
                    group.getJSONArray("members").map { GroupPerson(it.getString("did"), it.getString("role")) })
            } to body.getJSONArray("invitations").map {
                Invitation(it.getString("id"), it.getString("groupName"), it.getString("invitedByDid"),
                    it.getString("role"), it.getString("expiresAt"))
            }
        }
    }

    fun applications(): List<Application> {
        val body = api.get("/groups/join-requests")
        return decode {
            // A moderator's response also holds other people's applications. Drop them before reading them.
            body.getJSONArray("requests").map { it }.filter { it.getString("requesterDid") == did }.map {
                Application(it.getString("id"), it.getString("groupId"), it.getString("groupName"),
                    if (it.isNull("introduction")) null else it.getString("introduction"),
                    it.getString("status"), it.getString("expiresAt"))
            }
        }
    }

    fun publicGroup(id: String): PublicGroup {
        val body = api.get("/groups/details", mapOf("groupId" to id))
        return decode {
            body.getJSONObject("group").let {
                PublicGroup(it.getString("id"), it.getString("name"), it.getString("purpose"),
                    it.getString("description"), it.getInt("memberCount"))
            }
        }
    }

    // Changes ignore the response: the screen reads the server again afterwards.
    fun leave(groupId: String, key: String) = change("/groups/departures", JSONObject().put("groupId", groupId), key)
    fun respond(token: String, accept: Boolean, key: String) = change("/groups/invitation-responses",
        JSONObject().put("token", token).put("action", if (accept) "accept" else "reject"), key)
    fun apply(groupId: String, introduction: String, key: String) = change("/groups/join-requests",
        JSONObject().put("groupId", groupId).put("introduction", introduction), key)
    fun withdraw(groupId: String, requestId: String, key: String) = change("/groups/join-decisions",
        JSONObject().put("groupId", groupId).put("requestId", requestId).put("action", "withdraw"), key)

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
