package org.example.patchwork.shell.saved

import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

/**
 * One thing the member keeps. A [kind] this app does not know has neither a listing nor a search,
 * so it can only be removed. [name] is empty for a resource that is no longer listed.
 */
data class SavedItem(val id: String, val kind: String, val resourceUri: String = "", val name: String = "",
    val search: OpenedSearch? = null, val alerts: Boolean = false) {
    val isResource get() = kind == "resource"
    val isSearch get() = kind == "search"
    val canOpen get() = (isResource && resourceUri.isNotEmpty()) || search != null

    // What someone saved must not reach a log through this object.
    override fun toString() = "SavedItem(redacted)"
}

private const val PATH = "/account/saved-discovery"

/** The signed-in member's saved listings and searches. Every call blocks. */
class SavedApi(private val api: MemberApi) {
    /** Newest first, as the server sends them. Reading [geography] blocks. */
    fun list(geography: () -> PublicGeography): List<SavedItem> {
        val response = api.get(PATH)
        return try {
            val rows = response.getJSONArray("items")
            List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val kind = row.getString("kind")
                SavedItem(row.getString("id"), kind,
                    if (kind == "resource") row.getString("resourceUri") else "",
                    row.optString("name"),
                    if (kind == "search") openSearch(row.getJSONObject("search"), geography) else null,
                    row.optBoolean("alertsEnabled"))
            }
        } catch (_: JSONException) {
            // A parser's message can quote the response, so none of it is kept.
            throw MemberFailure("INVALID_RESPONSE")
        }
    }

    /** Saving the same listing or search again keeps one item. */
    fun save(input: JSONObject, key: String) {
        api.send("PUT", PATH, input, key)
    }

    fun remove(id: String, key: String) {
        api.send("DELETE", PATH, JSONObject().put("id", id), key)
    }

    fun setAlerts(id: String, enabled: Boolean, key: String) {
        api.send("PUT", "$PATH/alerts", JSONObject().put("id", id).put("enabled", enabled), key)
    }
}

fun resourceToSave(uri: String): JSONObject = JSONObject().put("kind", "resource").put("resourceUri", uri)

fun searchInput(search: JSONObject): JSONObject = JSONObject().put("kind", "search").put("search", search)
