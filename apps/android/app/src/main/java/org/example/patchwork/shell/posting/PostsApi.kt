package org.example.patchwork.shell.posting

import androidx.annotation.StringRes
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.json.JSONException
import org.json.JSONObject

private const val COLLECTION = "app.patchwork.aid.post"
private val closedPublicly = setOf("resolved", "closed")

/** One line of the member's own list. [status] and [publicationState] are the server's words. */
data class PostRow(val uri: String, val title: String, val offer: Boolean, val status: String, val publicationState: String)

data class PostPage(val rows: List<PostRow>, val page: Int, val hasNext: Boolean)

/** The member's public record as it is now. A change names [cid], so it cannot overwrite a version nobody saw. */
class OwnPost(val uri: String, val cid: String, val record: JSONObject) {
    val title: String = record.getString("title")
    val description: String = record.getString("description")
    val closed = record.getString("status") in closedPublicly
    private val location = record.getJSONObject("location")
    /** Set when the post shows a county and not a ZIP. */
    val countyId: String? = location.optString("countyId").ifEmpty { null }
    val area: String = location.optString("areaLabel").ifEmpty { location.optString("postalCode") }

    /** The record as a form, or null when it holds something this version of the app does not know. */
    val draft: PostingDraft? = AidCategory.entries.find { it.wire == record.getString("category") }?.let { category ->
        val urgency = mapOf("low" to 2, "medium" to 3, "high" to 4, "critical" to 5)[record.getString("urgency")]
        val type = record.optString("postType", "request")
        if (urgency == null || type !in setOf("request", "offer")) null
        else PostingDraft(type == "offer", title, description, location.optString("postalCode"), category = category, urgency = urgency)
    }

    // Unlike the record, this may reach a log.
    override fun toString() = "OwnPost(redacted)"
}

/** What the server says can happen to a post, and whether its public copy has followed. */
data class PostLifecycle(val status: String, val next: List<String>, val syncState: String) {
    fun canClose(post: OwnPost) = !post.closed && status != "resolved" && "resolved" in next
    /** Closed here, but the public record does not say so yet. */
    fun needsSync(post: OwnPost) = syncState == "pending" || syncState == "failed" || (status == "resolved" && !post.closed)
}

/** Requests about the signed-in member's own posts. Every call blocks. */
class PostsApi(private val api: MemberApi, private val did: String) {
    /** Returns the post's address, and only when the server confirms the post is public. */
    fun publish(post: NormalizedPost, attempt: PublishAttempt): String {
        val response = api.send("POST", "/at/aid-posts", post.record(attempt.at), attempt.key)
        return decode { own(response).uri.also { require(it.startsWith("at://$did/$COLLECTION/")) } }
    }

    fun mine(page: Int): PostPage {
        val response = api.get("/account/requests", mapOf("page" to "$page"))
        return decode { PostPage(rows(response), response.getInt("page"), response.getBoolean("hasNextPage")) }
    }

    /** One post's line in the list, or null when the server no longer has it. */
    fun row(uri: String): PostRow? {
        val response = api.get("/account/requests", mapOf("uri" to uri))
        return decode { rows(response).find { it.uri == uri } }
    }

    fun read(uri: String): OwnPost {
        val response = api.get("/at/aid-posts", mapOf("uri" to uri))
        return decode { own(response).also { require(it.uri == uri) } }
    }

    fun lifecycle(uri: String): PostLifecycle {
        val response = api.get("/aid/post/lifecycle", mapOf("postUri" to uri))
        return decode {
            require(response.getString("postUri") == uri)
            val next = response.getJSONArray("validTransitions")
            PostLifecycle(response.getString("currentStatus"), (0 until next.length()).map { next.getString(it) },
                response.optString("publicSyncState"))
        }
    }

    fun update(current: OwnPost, post: NormalizedPost, at: String, key: String) {
        val response = api.send("PUT", "/at/aid-posts", reference(current).put("record", post.record(at, current.record)), key)
        decode { require(own(response).uri == current.uri) }
    }

    /** Closes the post in Patchwork. [sync] then closes the public copy, as the web page does. */
    fun close(uri: String, at: String, key: String) {
        api.send("POST", "/aid/post/transition",
            JSONObject().put("postUri", uri).put("targetStatus", "resolved").put("now", at), key)
    }

    fun sync(current: OwnPost, at: String, key: String) {
        api.send("POST", "/at/aid-posts/status/reconcile", reference(current).put("updatedAt", at), key)
    }

    fun delete(current: OwnPost, key: String) {
        api.send("DELETE", "/at/aid-posts", reference(current), key)
    }

    private fun reference(post: OwnPost) = JSONObject().put("uri", post.uri).put("expectedCid", post.cid)

    private fun own(response: JSONObject) =
        OwnPost(response.getString("uri"), response.getString("cid").also { require(it.isNotEmpty()) }, response.getJSONObject("record"))

    private fun rows(response: JSONObject) = response.getJSONArray("requests").let { rows ->
        (0 until rows.length()).map { rows.getJSONObject(it) }.map {
            PostRow(it.getString("uri"), it.getString("title"), it.optString("postType") == "offer",
                it.getString("status"), it.optString("publicationState"))
        }
    }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}

private val refusals = setOf("INVALID_COMMAND", "INVALID_RECORD", "INVALID_URI", "NOT_FOUND", "POSTAL_CODE_REQUIRED",
    "POST_TYPE_FIXED", "MAINTENANCE_MODE_ACTIVE", "SUBMISSION_SAFETY_UNAVAILABLE", "REVISION_CONFLICT")

/** The server said no and changed nothing. After any other failure the change may have gone through. */
internal val MemberFailure.refused: Boolean get() = status in setOf(401, 403, 404, 409, 422, 429) || code in refusals

/**
 * Whether this answer settles a try at publishing. After an earlier try without an answer, only the safety
 * review does: the server repeats its first decision for a key, so that try was refused as well.
 */
internal fun MemberFailure.settlesPublishing(retry: Boolean): Boolean =
    if (retry) status == 422 else refused && status != 409 && code != "REVISION_CONFLICT"

enum class RefusalPlace { AREA, TEXT, ACTION }

/** Why the server refused what was written, in the app's words, and which part of the form it is about. */
data class PostRefusal(val place: RefusalPlace, @StringRes val text: Int)

internal fun postRefusal(failure: MemberFailure): PostRefusal = when (failure.code) {
    "US_LOCATION_REQUIRED", "APPROXIMATE_LOCATION_REQUIRED", "POSTAL_CODE_REQUIRED" ->
        PostRefusal(RefusalPlace.AREA, R.string.posting_refused_area)
    "SENSITIVE_DATA_REVIEW" -> PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_private)
    "EMERGENCY_INTENT_REVIEW" -> PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_emergency)
    "SUBMISSION_TOO_LONG" -> PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_long)
    "SUBMISSION_SAFETY_UNAVAILABLE" -> PostRefusal(RefusalPlace.ACTION, R.string.posting_safety_unavailable)
    "INVALID_COMMAND", "INVALID_RECORD" -> PostRefusal(RefusalPlace.ACTION, R.string.posting_refused_invalid)
    else -> if (failure.status == 422) PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_review)
        else PostRefusal(RefusalPlace.ACTION, memberFailureText(failure.code))
}
