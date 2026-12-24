package org.example.patchwork.shell.offers

import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** The public post someone is responding to. Every value is the server's word. */
data class AidPost(val uri: String, val title: String, val summary: String, val type: String, val status: String, val origin: String)

/** An offer to help with a request, or an ask for something offered. */
class Offer(val id: String, val uri: String, val ask: Boolean, val received: Boolean, val note: String?,
    val status: String, val expiresAt: String) {
    val pending = status == "pending"
    // The note is private, and this may reach a log.
    override fun toString() = "Offer(redacted)"
}

/** What an accepted offer became. Only then does the server say who the other person is. */
class Agreement(val offerId: String, val uri: String, val status: String, val counterpart: String) {
    override fun toString() = "Agreement(redacted)"
}

/** Places for helpers on one of the member's own requests. One place until the owner sets a number. */
data class Pickup(val uri: String, val capacity: Int, val configured: Boolean, val status: String, val occupied: Int, val active: Int) {
    val finished = status in setOf("resolved", "archived")
    /** A status this version of the app does not know allows nothing. */
    val open = status in setOf("open", "triaged", "assigned", "in_progress")
    val full = configured && occupied >= capacity
}

class Coordination(val offers: List<Offer>, val agreements: List<Agreement>, val pickups: List<Pickup>) {
    fun pickup(uri: String) = pickups.find { it.uri == uri }
    /** The member's own answer that still stands: waiting, or accepted and going on. */
    fun standing(uri: String): Offer? = offers.find { it.uri == uri && !it.received && (it.pending ||
        it.status == "accepted" && agreement(it)?.status in setOf("active", "completed")) }
    fun agreement(offer: Offer) = agreements.find { it.offerId == offer.id }
}

enum class ReasonKind { CATEGORY, AVAILABILITY, DISTANCE, DISTANCE_COUNTY, DISTANCE_UNKNOWN, LANGUAGES, LANGUAGES_ANY,
    ACCESS, ACCESS_ANY, VERIFIED, NOT_VERIFIED, RESOURCE_CATEGORY, RESOURCE_VERIFIED, OTHER }

/** One reason for a suggestion. [ReasonKind.OTHER] keeps the server's own sentence. */
data class Reason(val kind: ReasonKind, val value: String = "")

/** A volunteer without a name, or a public listing whose address is [ref]. */
data class Suggestion(val ref: String, val kind: String, val label: String, val reasons: List<Reason>)

private val fixedReasons = mapOf(
    "Approximate distance is unavailable." to ReasonKind.DISTANCE_UNKNOWN,
    "No language requirement was specified." to ReasonKind.LANGUAGES_ANY,
    "No accessibility requirement was specified." to ReasonKind.ACCESS_ANY,
    "Volunteer verification is active." to ReasonKind.VERIFIED,
    "Volunteer verification is not active." to ReasonKind.NOT_VERIFIED,
    "Resource verification and stewardship are active." to ReasonKind.RESOURCE_VERIFIED)
private val reasonsWithValue = listOf(
    Regex("Supports ([a-z-]+)\\.") to ReasonKind.CATEGORY,
    Regex("Availability is ([a-z0-9-]+)\\.") to ReasonKind.AVAILABILITY,
    Regex("Approximate distance is ([0-9]+\\.[0-9]) km\\.") to ReasonKind.DISTANCE,
    Regex("Approximate distance is ([0-9]+\\.[0-9]) km from the county area\\.") to ReasonKind.DISTANCE_COUNTY,
    Regex("Matches requested languages: (.+)\\.") to ReasonKind.LANGUAGES,
    Regex("Matches accessibility needs: (.+)\\.") to ReasonKind.ACCESS,
    Regex("Resource category matches ([a-z-]+)\\.") to ReasonKind.RESOURCE_CATEGORY)

/** The server sends its reasons as English sentences. The known ones can then be shown in the app's language. */
fun reason(sentence: String): Reason = fixedReasons[sentence]?.let { Reason(it) }
    ?: reasonsWithValue.firstNotNullOfOrNull { (pattern, kind) ->
        pattern.matchEntire(sentence)?.let { Reason(kind, it.groupValues[1]) }
    } ?: Reason(ReasonKind.OTHER, sentence)

/** Requests about offers and asks. Every call blocks. */
class OffersApi(private val api: MemberApi, private val did: String) {
    /** A post's address starts with the account that wrote it. */
    fun owns(uri: String) = uri.startsWith("at://$did/")

    /** Null when the server has no such post for this member, for example after a block. */
    fun post(uri: String): AidPost? {
        val response = try { api.get("/query/aid-post", mapOf("uri" to uri)) } catch (failure: MemberFailure) {
            if (failure.status == 404) return null
            throw failure
        }
        return decode {
            val row = response.getJSONArray("results").getJSONObject(0)
            require(row.getString("uri") == uri)
            AidPost(uri, row.getString("title"), row.optString("summary"), row.optString("postType", "request"),
                row.getString("status"), row.optString("recordOrigin"))
        }
    }

    fun mine(): Coordination {
        val response = api.get("/coordination/mine")
        return decode {
            Coordination(response.getJSONArray("offers").map(::offer), response.getJSONArray("connections").map(::agreement),
                response.getJSONArray("pickups").map(::pickup))
        }
    }

    /** Titles of the member's newest posts. The offers themselves only name an address. */
    fun titles(): Map<String, String> {
        val response = api.get("/account/requests", mapOf("page" to "1"))
        return decode { response.getJSONArray("requests").map { it.getString("uri") to it.getString("title") }.toMap() }
    }

    fun respond(uri: String, note: String?, key: String) {
        val response = api.send("POST", "/coordination/offers",
            JSONObject().put("requestUri", uri).put("note", note ?: JSONObject.NULL), key)
        decode { require(offer(response.getJSONObject("offer")).let { it.uri == uri && !it.received && it.pending }) }
    }

    fun decide(id: String, decision: Decision, key: String) {
        val response = api.send("POST", "/coordination/offer-decisions",
            JSONObject().put("offerId", id).put("decision", decision.wire), key)
        decode {
            val decided = offer(response.getJSONObject("offer"))
            require(decided.id == id && decided.status == decision.status)
            if (decision == Decision.ACCEPT) require(agreement(response.getJSONObject("connection")).offerId == id)
        }
    }

    fun setCapacity(uri: String, capacity: Int, key: String) = pickup(uri, key) { put("action", "set-capacity").put("helperCapacity", capacity) }
    fun closePickup(uri: String, key: String) = pickup(uri, key) { put("action", "close") }

    private fun pickup(uri: String, key: String, change: JSONObject.() -> Unit) {
        val response = api.send("POST", "/coordination/pickups", JSONObject().put("requestUri", uri).apply(change), key)
        decode { require(pickup(response.getJSONObject("pickup")).uri == uri) }
    }

    fun suggestions(uri: String, languages: List<String>, needs: List<String>, key: String): List<Suggestion> {
        val response = api.send("POST", "/coordination/matches", JSONObject().put("requestUri", uri)
            .put("requiredLanguages", JSONArray(languages)).put("accessibilityNeeds", JSONArray(needs)), key)
        return decode {
            require(response.getString("requestUri") == uri)
            // The screen says nobody is scored or assigned, so an answer that says otherwise is not shown.
            response.getJSONObject("policy").let {
                require(!it.getBoolean("opaqueReputationScoreUsed") && !it.getBoolean("automaticAssignment"))
            }
            response.getJSONArray("candidates").map { row ->
                val reasons = row.getJSONArray("explanations")
                Suggestion(row.getString("candidateRef"), row.getString("kind"), row.getString("label"),
                    List(reasons.length()) { reason(reasons.getString(it)) })
            }
        }
    }

    private fun offer(row: JSONObject) = Offer(row.getString("id"), row.getString("requestUri"), row.optString("postType") == "offer",
        when (row.getString("direction")) { "received" -> true; "sent" -> false; else -> throw IllegalArgumentException() },
        if (row.isNull("note")) null else row.getString("note"), row.getString("status"), row.getString("expiresAt"))

    private fun agreement(row: JSONObject) =
        Agreement(row.getString("offerId"), row.getString("requestUri"), row.getString("status"), row.getString("counterpartDid"))

    private fun pickup(row: JSONObject) = Pickup(row.getString("requestUri"), row.getInt("helperCapacity"),
        row.getBoolean("configured"), row.getString("status"), row.getInt("occupied"), row.getInt("active"))

    private fun <T> JSONArray.map(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }

    private fun <T> decode(read: () -> T): T = try { read() } catch (_: JSONException) {
        throw MemberFailure("INVALID_RESPONSE", 200)
    } catch (_: IllegalArgumentException) { throw MemberFailure("INVALID_RESPONSE", 200) }
}

enum class Decision(val wire: String, val status: String) {
    ACCEPT("accept", "accepted"), DECLINE("decline", "declined"), WITHDRAW("cancel", "cancelled")
}
