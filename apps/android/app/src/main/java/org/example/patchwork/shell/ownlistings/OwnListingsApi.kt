package org.example.patchwork.shell.ownlistings

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject

private const val COLLECTION = "app.patchwork.directory.resource"
private const val PATH = "/at/directory-resources"

/** Whether the record is in this account. The server refuses a change to any other. */
internal fun isOwnListing(uri: String, did: String) = did.isNotEmpty() && uri.startsWith("at://$did/$COLLECTION/")

/** The signed-in member's own directory records. Every call blocks. */
class OwnListingsApi(private val api: MemberApi, private val did: String) {
    fun read(uri: String): OwnListing {
        val response = api.get(PATH, mapOf("uri" to uri))
        return decode { listing(response).also { require(it.uri == uri) } }
    }

    fun publish(record: JSONObject, key: String): OwnListing {
        val response = api.send("POST", PATH, record, key)
        return decode { listing(response).also { require(isOwnListing(it.uri, did)) } }
    }

    fun save(current: OwnListing, record: JSONObject, key: String) {
        val response = api.send("PUT", PATH, reference(current).put("record", record), key)
        decode { require(listing(response).uri == current.uri) }
    }

    fun delete(current: OwnListing, key: String) {
        api.send("DELETE", PATH, reference(current), key)
    }

    private fun reference(listing: OwnListing) = JSONObject().put("uri", listing.uri).put("expectedCid", listing.cid)

    private fun listing(response: JSONObject) = OwnListing(response.getString("uri"),
        response.getString("cid").also { require(it.isNotEmpty()) }, response.getJSONObject("record"))

    // A parser's message can quote the response, so none of it is kept.
    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}
