package org.example.patchwork.shell.chat

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.json.JSONException
import org.json.JSONObject

/** The server refuses longer messages. */
const val MESSAGE_LIMIT = 2000
const val PAGE_SIZE = 30

/** Which conversation to open. */
sealed interface ChatTarget {
    /** The conversation of an accepted connection. The server makes it when there is none yet. */
    data class Connection(val id: String) : ChatTarget
    /** The conversation of a group's room, which every member of the group shares. The server makes it too. */
    data class Room(val id: String) : ChatTarget
    /** One that exists already, such as the one about a request to join a group. */
    data class Conversation(val id: String) : ChatTarget
}

/** The conversations this version of the app knows. It opens no other. */
enum class ChatKind(val wire: String) {
    DIRECT("direct"), ROOM("group"), JOIN_REQUEST("join-request");
    companion object {
        fun of(wire: String?) = entries.find { it.wire == wire }
    }
}

/**
 * [scope] is the connection, room or join request it belongs to. [title] is the server's name for it, and
 * [counterpart] the other person of a direct one. [readThrough] is the sequence of the last message this
 * member has read.
 */
class Conversation(val id: String, val kind: ChatKind, val scope: String, val title: String,
    val counterpart: String?, val readThrough: Long) {
    fun isAt(target: ChatTarget?) = when (target) {
        is ChatTarget.Connection -> kind == ChatKind.DIRECT && scope == target.id
        is ChatTarget.Room -> kind == ChatKind.ROOM && scope == target.id
        is ChatTarget.Conversation -> id == target.id
        null -> false
    }

    // It is private, and this may reach a log.
    override fun toString() = "Conversation(redacted)"
}

/** [own] is one this member wrote. [body] is missing when the message was removed, or has a status this version of the app does not know. */
class Message(val id: String, val sequence: Long, val author: String?, val own: Boolean, val body: String?,
    val receipt: String?, val createdAt: String) {
    override fun toString() = "Message(redacted)"
}

/** Messages, oldest first. [next] asks for the ones before them, and is null when there are none. */
class Page(val messages: List<Message>, val next: Long?) {
    override fun toString() = "Page(redacted)"
}

/** Requests for one conversation. Every call blocks. The server checks access again on each of them. */
class ChatApi(private val api: MemberApi, private val did: String) {
    private val accounts = OrganizationsApi(api)

    /** Repeating this is safe: the server keeps one conversation for a connection or room. */
    fun open(target: ChatTarget, key: String): Conversation {
        val id = when (target) {
            is ChatTarget.Conversation -> target.id
            is ChatTarget.Connection -> make(ChatKind.DIRECT, "connectionId", target.id, key)
            is ChatTarget.Room -> make(ChatKind.ROOM, "roomId", target.id, key)
        }
        // Only the list says what this member has read.
        val response = api.get("/chat/conversations")
        return decode {
            val rows = response.getJSONArray("conversations")
            List(rows.length()) { rows.getJSONObject(it) }.find { it.getString("id") == id }?.let(::conversation)
        }?.takeIf { it.isAt(target) } ?: throw MemberFailure("CHAT_CONVERSATION_NOT_FOUND", 404)
    }

    private fun make(kind: ChatKind, scope: String, id: String, key: String): String {
        val response = api.send("POST", "/chat/conversations", JSONObject().put("kind", kind.wire).put(scope, id), key)
        return decode { response.getJSONObject("conversation").getString("id") }
    }

    private fun conversation(row: JSONObject): Conversation? {
        val kind = ChatKind.of(row.getString("kind")) ?: return null
        return Conversation(row.getString("id"), kind, row.getString(when (kind) {
            ChatKind.DIRECT -> "connectionId"
            ChatKind.ROOM -> "roomId"
            ChatKind.JOIN_REQUEST -> "joinRequestId"
        }), row.getString("title"), if (kind == ChatKind.DIRECT) row.getString("counterpartDid") else null,
            row.getLong("lastReadSequence"))
    }

    /** The verified handles of these people, as far as the server knows them. */
    fun handles(of: List<String>): Map<String, String> = accounts.handles(of)

    fun messages(id: String, limit: Int, before: Long? = null): Page {
        val response = api.get("/chat/messages", buildMap {
            put("conversationId", id)
            put("limit", limit.toString())
            if (before != null) put("before", before.toString())
        })
        return decode {
            val rows = response.getJSONArray("messages")
            Page(List(rows.length()) { message(rows.getJSONObject(it), id) }.sortedBy { it.sequence },
                if (response.isNull("nextCursor")) null else response.getLong("nextCursor"))
        }
    }

    /** [key] names the message too, so the server stores it once. */
    fun send(id: String, body: String, key: String) {
        val response = api.send("POST", "/chat/messages",
            JSONObject().put("conversationId", id).put("clientMessageId", key).put("body", body), key)
        decode { require(message(response.getJSONObject("message"), id).own) }
    }

    fun markRead(id: String, through: String, key: String) {
        api.send("POST", "/chat/read", JSONObject().put("conversationId", id).put("throughMessageId", through), key)
    }

    /** Takes the text of this member's own message away for everyone, and answers what is left of it. */
    fun remove(id: String, message: String, key: String): Message {
        val response = api.send("POST", "/chat/messages/redactions",
            JSONObject().put("conversationId", id).put("messageId", message), key)
        return decode { message(response.getJSONObject("message"), id).also { require(it.id == message && it.body == null) } }
    }

    /** Names the message and nothing else. As on the website, the reason is always "other". */
    fun report(id: String, message: String, key: String) {
        val response = api.send("POST", "/chat/reports",
            JSONObject().put("conversationId", id).put("messageId", message).put("reason", "other"), key)
        decode { response.getJSONObject("report").getString("id") }
    }

    private fun message(row: JSONObject, conversation: String): Message {
        require(row.getString("conversationId") == conversation)
        fun optional(name: String) = if (row.isNull(name)) null else row.getString(name)
        val author = optional("authorDid")
        return Message(row.getString("id"), row.getLong("sequence"), author, author == did,
            if (row.getString("status") == "active") row.getString("body") else null,
            optional("deliveryState"), row.getString("createdAt"))
    }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}
