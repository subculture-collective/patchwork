package org.example.patchwork.shell.notifications

import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.profile.copy
import org.example.patchwork.shell.profile.decoding
import org.example.patchwork.shell.profile.loadPreferences
import org.example.patchwork.shell.profile.savePreferences
import org.json.JSONObject

/** One notification as the server wrote it. [path] is where the website leads; only links/ may read it. */
data class MemberNotification(val id: String, val title: String, val body: String, val read: Boolean,
    val archived: Boolean, val path: String?, val createdAt: String) {
    // It may say something private, and this may reach a log.
    override fun toString() = "MemberNotification(redacted)"
}

/** [total] counts what is not archived. [next] is missing on the last page. */
data class NotificationPage(val items: List<MemberNotification>, val total: Int, val unread: Int, val next: String?)

enum class NotificationFilter(val wire: String) { ACTIVE("all"), UNREAD("unread"), READ("read"), ARCHIVED("archived") }

/** The address that gets email. [push] is the account's choice for all its phones and browsers. */
data class Channels(val email: Boolean, val push: Boolean, val address: String?, val verified: Boolean) {
    override fun toString() = "Channels(redacted)"
}

/** The answer to registering a phone. False means that nothing is sent to phones yet. */
data class Registered(val deliveryAvailable: Boolean)

/** Every call blocks. */
class NotificationsApi(private val api: MemberApi) {
    fun list(filter: NotificationFilter, cursor: String? = null, limit: Int = PAGE): NotificationPage = decoding {
        val body = api.get("/notifications", buildMap {
            put("filter", filter.wire)
            put("limit", limit.toString())
            cursor?.let { put("cursor", it) }
        })
        val items = body.getJSONArray("items")
        NotificationPage((0 until items.length()).map { notification(items.getJSONObject(it)) }, body.getInt("total"),
            body.getInt("unread"), body.optString("nextCursor").ifEmpty { null })
    }

    /** The server answers no request for one notification, so this looks through the list and then the archive. */
    fun find(id: String): MemberNotification? {
        for (filter in listOf(NotificationFilter.ACTIVE, NotificationFilter.ARCHIVED)) {
            var page = list(filter, limit = 100)
            for (more in 1..MAX_PAGES) {
                page.items.find { it.id == id }?.let { return it }
                page = list(filter, page.next ?: break, limit = 100)
            }
        }
        return null
    }

    fun mark(id: String, read: Boolean, key: String) {
        api.send("POST", "/notifications/read", JSONObject().put("notificationId", id).put("read", read), key)
    }
    fun markAllRead(key: String) { api.send("POST", "/notifications/read-all", JSONObject(), key) }
    fun archive(id: String, key: String) {
        api.send("POST", "/notifications/archive", JSONObject().put("notificationId", id), key)
    }

    fun channels(): Channels = decoding {
        val body = api.get("/notifications/channels")
        val chosen = body.getJSONObject("preferences")
        val email = body.optJSONObject("email")
        Channels(chosen.getBoolean("email"), chosen.getBoolean("push"), email?.getString("address"),
            email?.getBoolean("verified") == true)
    }

    fun addEmail(address: String, key: String) { api.send("POST", "/notifications/email", JSONObject().put("email", address), key) }
    fun confirmEmail(token: String, key: String) {
        api.send("POST", "/notifications/email/confirm", JSONObject().put("token", token), key)
    }
    fun removeEmail(key: String) { api.send("DELETE", "/notifications/email", JSONObject(), key) }

    /**
     * Changes one channel of the account's preferences and leaves every other preference as it is. A retry reads
     * them again and can send something else, so each try has its own key; sending the same choice twice is harmless.
     */
    fun choose(channel: String, on: Boolean) {
        val current = loadPreferences(api)
        if (decoding { current.getJSONObject("notifications").getBoolean(channel) } == on) return
        val next = current.copy().apply { getJSONObject("notifications").put(channel, on) }
        savePreferences(api, JSONObject().put("preferences", next), UUID.randomUUID().toString())
    }

    /** Registering again replaces the earlier registration, so each try has its own key. */
    fun register(installation: String, token: String): Registered = decoding {
        Registered(api.send("POST", "/notifications/installations", JSONObject().put("platform", "fcm")
            .put("installationId", installation).put("token", token), UUID.randomUUID().toString()).getBoolean("deliveryAvailable"))
    }
    fun unregister(installation: String) {
        api.send("DELETE", "/notifications/installations", JSONObject().put("installationId", installation),
            UUID.randomUUID().toString())
    }

    private fun notification(json: JSONObject) = MemberNotification(json.getString("id"), json.getString("title"),
        json.getString("body"), json.getBoolean("read"), json.getBoolean("archived"),
        json.optString("actionUrl").takeIf { !json.isNull("actionUrl") && it.isNotEmpty() }, json.getString("createdAt"))

    private companion object {
        const val PAGE = 20
        const val MAX_PAGES = 10
    }
}

/** The confirmation code in [input]: the code itself, or the link from the email that holds it. */
fun emailToken(input: String): String? {
    val text = input.trim()
    val code = if ("://" !in text) text else try {
        URI(text).rawQuery.orEmpty().split("&").singleOrNull { it.startsWith("emailToken=") }
            ?.let { URLDecoder.decode(it.removePrefix("emailToken="), "UTF-8") }
    } catch (_: Exception) { null }
    return code?.takeIf { Regex("[A-Za-z0-9_-]{43}").matches(it) }
}
