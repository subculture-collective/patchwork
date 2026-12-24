package org.example.patchwork.shell.inbox

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.example.patchwork.shell.chat.ChatKind
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.location.LocationTarget
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.json.JSONException
import org.json.JSONObject

/** The server sends the newest entries only, and has no way to ask for older ones. */
const val ENTRY_LIMIT = 100

/** One line of activity. The title and summary are the server's, in the language saved for the account. */
class Entry(val id: String, val type: String, val title: String, val summary: String, val actionUrl: String,
    val requestUri: String?, val offerId: String?, val occurredAt: String, val unread: Boolean, val kind: String? = null) {
    // It is private, and this may reach a log.
    override fun toString() = "Entry(redacted)"
}

/** An accepted offer or ask, between this member and [counterpart]. [ownPost] means the post is this member's. */
class Connection(val id: String, val offerId: String, val uri: String, val postType: String, val status: String,
    val counterpart: String, val ownPost: Boolean, val acceptedAt: String, val completedAt: String?) {
    /** A status this version of the app does not know allows nothing. */
    val active = status == "active"
    override fun toString() = "Connection(redacted)"
}

/** The accepted connections, and which post each offer or ask was about. */
class Connections(val all: List<Connection>, val offerPosts: Map<String, String>)

/** Somewhere an entry or a button leads. */
sealed interface Place {
    data class Post(val uri: String) : Place
    data class Arrangement(val id: String) : Place
    data class Chat(val target: ChatTarget) : Place
    class Location(val target: LocationTarget) : Place
    data object Offers : Place
    data object Posts : Place
    data object Groups : Place
    data object Organizations : Place
    /** Something the app cannot show yet. */
    data object Website : Place
}

private val aidPost = Regex("at://did:[^/]+/app\\.patchwork\\.aid\\.post/[^/]+")

class Inbox(val entries: List<Entry>, val unread: Int, private val connections: Connections,
    val handles: Map<String, String> = emptyMap()) {
    val arrangements get() = connections.all

    fun arrangement(id: String?) = arrangements.find { it.id == id }

    /** Where [entry] leads. Its address is the website's, so only the ones listed here are followed. */
    fun place(entry: Entry): Place? {
        val path = entry.actionUrl.takeIf { it.startsWith("/") && !it.startsWith("//") } ?: return null
        val url = "https://patchwork.invalid$path".toHttpUrlOrNull() ?: return null
        return when (url.encodedPath) {
            "/inbox", "/scheduling" -> arrangement(url.queryParameter("connection"))?.let { Place.Arrangement(it.id) }
                ?: (url.queryParameter("uri") ?: entry.requestUri ?: connections.offerPosts[entry.offerId])
                    ?.takeIf(aidPost::matches)?.let { Place.Post(it) }
            "/groups" -> Place.Groups
            "/organizations" -> Place.Organizations
            "/chat" -> url.queryParameter("conversation")?.takeIf { ChatKind.of(entry.kind) != null }
                ?.let { Place.Chat(ChatTarget.Conversation(it)) } ?: Place.Website
            "/verification" -> Place.Website
            else -> null
        }
    }

    override fun toString() = "Inbox(redacted)"
}

enum class Step(val wire: String, val status: String) { COMPLETE("complete", "completed"), CANCEL("cancel", "cancelled") }

/** Requests for the inbox. Every call blocks. */
class InboxApi(private val api: MemberApi, private val did: String) {
    private val accounts = OrganizationsApi(api)

    fun connections(): Connections {
        val response = api.get("/coordination/mine")
        return decode {
            val offers = response.getJSONArray("offers")
            val connections = response.getJSONArray("connections")
            Connections(List(connections.length()) { connection(connections.getJSONObject(it)) },
                List(offers.length()) { offers.getJSONObject(it) }.associate { it.getString("id") to it.getString("requestUri") })
        }
    }

    /** The entries, newest first, and how many of them are unread. */
    fun entries(unreadOnly: Boolean): Pair<List<Entry>, Int> {
        val response = api.get("/inbox", mapOf("unread" to unreadOnly.toString()))
        return decode {
            val items = response.getJSONArray("items")
            List(items.length()) { entry(items.getJSONObject(it)) } to response.getInt("unread")
        }
    }

    /** Verified handles of the other people. An account without one is left out. */
    fun handles(dids: List<String>): Map<String, String> = accounts.handles(dids.distinct() - did)

    fun markRead(id: String, key: String) {
        val response = api.send("POST", "/inbox/read", JSONObject().put("itemId", id), key)
        decode { require(response.getString("itemId") == id && !response.isNull("readAt")) }
    }

    fun change(id: String, step: Step, key: String) {
        val response = api.send("POST", "/coordination/connections",
            JSONObject().put("connectionId", id).put("action", step.wire), key)
        decode { connection(response.getJSONObject("connection")).let { require(it.id == id && it.status == step.status) } }
    }

    private fun entry(row: JSONObject): Entry {
        val about = row.getJSONObject("metadata")
        return Entry(row.getString("id"), row.getString("type"), row.getString("title"), row.getString("summary"),
            row.getString("actionUrl"), about.optString("requestUri").ifEmpty { null },
            about.optString("offerId").ifEmpty { null }, row.getString("occurredAt"), row.isNull("readAt"),
            about.optString("kind").ifEmpty { null })
    }

    /** Only a connection that names this member and the other one is shown. */
    private fun connection(row: JSONObject): Connection {
        val requester = row.getString("requesterDid")
        val helper = row.getString("helperDid")
        val counterpart = row.getString("counterpartDid")
        require(requester == did && counterpart == helper || helper == did && counterpart == requester)
        return Connection(row.getString("id"), row.getString("offerId"), row.getString("requestUri"),
            row.optString("postType", "request"), row.getString("status"), counterpart, requester == did,
            row.getString("acceptedAt"), if (row.isNull("completedAt")) null else row.getString("completedAt"))
    }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}
