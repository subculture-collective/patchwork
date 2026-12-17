package org.example.patchwork.shell

import okhttp3.Response
import org.json.JSONObject

internal enum class MemberEndpoint { PUBLICATIONS, CONNECTIONS, MESSAGES }

internal sealed interface MemberRead {
    class Publications(val requests: List<Publication>, val hasNextPage: Boolean) : MemberRead
    class Connections(val connections: List<Connection>) : MemberRead
    class Messages(val messages: List<Message>, val nextCursor: Long?) : MemberRead
    object AuthenticationRequired : MemberRead
    object Inaccessible : MemberRead
    object Invalid : MemberRead
}

// Avoid generated toString methods that expose member data.
internal class Publication(val uri: String, val title: String, val state: String, val publication: String)
internal class Connection(val id: String, val counterpartDid: String, val status: String,
                          val completedAt: String?, val postType: String)
internal class Message(val id: String, val body: String, val status: String,
                       val deliveryState: String?, val redactedAt: String?)

private fun JSONObject.text(key: String) = get(key) as String
private fun JSONObject.nullableText(key: String) = if (get(key) === JSONObject.NULL) null else text(key)
private fun String.known(vararg values: String) = if (this in values) this else "unknown"
private fun <T> JSONObject.rows(key: String, decode: JSONObject.() -> T): List<T> {
    val rows = getJSONArray(key)
    return List(rows.length()) { rows.getJSONObject(it).decode() }
}

// Own and close the response. Android JSON exceptions can contain the entire input.
internal fun decodeMember(endpoint: MemberEndpoint, response: Response): MemberRead = try {
    response.use {
        val json = JSONObject(requireNotNull(it.body).string())
        when (it.code) {
            401 -> if (json.getJSONObject("error").text("code") == "AUTHENTICATION_REQUIRED")
                MemberRead.AuthenticationRequired else MemberRead.Invalid
            409 -> if (json.getJSONObject("error").text("code") == "CHAT_PARTICIPANTS_BLOCKED")
                MemberRead.Inaccessible else MemberRead.Invalid
            200 -> when (endpoint) {
                MemberEndpoint.PUBLICATIONS -> MemberRead.Publications(json.rows("requests") {
                    Publication(
                        text("uri"), text("title"),
                        text("publicationState").known("projected", "indexing", "sync_pending", "failed", "conflict"),
                        text("publication").known("projected", "pending")
                    )
                }, json.get("hasNextPage") as Boolean)
                MemberEndpoint.CONNECTIONS -> MemberRead.Connections(json.rows("connections") {
                    Connection(
                        text("id"), text("counterpartDid"), text("status").known("active", "completed", "cancelled", "expired"),
                        nullableText("completedAt"),
                        if (has("postType")) text("postType").known("request", "offer") else "request"
                    )
                })
                MemberEndpoint.MESSAGES -> MemberRead.Messages(json.rows("messages") {
                    Message(
                        text("id"), text("body"), text("status").known("active", "redacted"),
                        nullableText("deliveryState")?.known("sent", "delivered", "read"), nullableText("redactedAt")
                    )
                }, when (val cursor = json.get("nextCursor")) {
                    JSONObject.NULL -> null
                    is Int -> cursor.toLong()
                    is Long -> cursor
                    else -> return MemberRead.Invalid
                })
            }
            else -> MemberRead.Invalid
        }
    }
} catch (_: Exception) {
    MemberRead.Invalid
}
