package org.example.patchwork.shell.outcomes

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The server's limit for a comment. */
const val MAX_COMMENT = 2000
private const val SAFETY = "safety-concern"

enum class Outcome(val wire: String) {
    SUCCESSFUL("successful"), PARTIALLY("partially-successful"), UNSUCCESSFUL("unsuccessful"),
    NO_RESPONSE("no-response"), CANCELLED("cancelled")
}

/** What the member has chosen and typed, and not yet seen recorded. */
data class Draft(val outcome: Outcome? = null, val rating: Int? = null, val comment: String = "",
    val unsafe: Boolean = false) {
    // It is private, and this may reach a log.
    override fun toString() = "Draft(redacted)"
}

/** What the server has recorded for this member. An outcome this version does not know is null. */
class Feedback(val connectionId: String, val outcome: Outcome?, val rating: Int, val comment: String?,
    val unsafe: Boolean, val submittedAt: String) {
    override fun toString() = "Feedback(redacted)"
}

/** Requests for this member's outcome feedback. Every call blocks. */
class OutcomesApi(private val api: MemberApi) {
    /** Only what this member recorded: the server shows nobody what the other person said. */
    fun mine(): List<Feedback> {
        val response = api.get("/outcomes/mine")
        return decode {
            val rows = response.getJSONArray("feedback")
            List(rows.length()) { feedback(rows.getJSONObject(it)) }
        }
    }

    /** [draft] must have an outcome and a rating. */
    fun record(connectionId: String, draft: Draft, key: String): Feedback {
        val body = JSONObject().put("connectionId", connectionId).put("outcome", requireNotNull(draft.outcome).wire)
            .put("rating", requireNotNull(draft.rating))
            .put("comment", draft.comment.trim().ifEmpty { null } ?: JSONObject.NULL)
            .put("tags", JSONArray().apply { if (draft.unsafe) put(SAFETY) })
        val response = api.send("POST", "/outcomes", body, key)
        return decode { feedback(response.getJSONObject("feedback")).also { require(it.connectionId == connectionId) } }
    }

    private fun feedback(row: JSONObject): Feedback {
        val wire = row.getString("outcome")
        val tags = row.getJSONArray("tags")
        return Feedback(row.getString("connectionId"), Outcome.entries.find { it.wire == wire }, row.getInt("rating"),
            if (row.isNull("comment")) null else row.getString("comment"),
            (0 until tags.length()).any { tags.getString(it) == SAFETY }, row.getString("submittedAt"))
    }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}
