package org.example.patchwork.shell.location

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// The classes in this package hold secrets and addresses. None is a data class, because a data class prints its fields.

/** A connection detail that one phone passes to the other through the server. */
sealed interface Signal
class Description(val offer: Boolean, val sdp: String) : Signal
class Candidate(val text: String, val mid: String?, val line: Int?, val fragment: String?) : Signal
object CandidatesDone : Signal

class RelayServer(val urls: List<String>, val username: String, val credential: String)
class Relay(val servers: List<RelayServer>)

/**
 * [relay] is missing when the server did not say to use one and nothing else. Then nothing may connect.
 * [serverMillis] is the server's time of day when it answered.
 */
class LocationSession(val id: String, val offers: Boolean, val ownProof: String, val peerProof: String, val relay: Relay?,
    val lifeMillis: Long, val serverMillis: Long, val signals: List<Pair<Int, Signal>>)

/** [session] is missing while there is none and also once it is over. */
class LocationAnswer(val agreed: Boolean, val freshMillis: Long, val session: LocationSession?)

/** What the server does for one connection. Each call throws [MemberFailure] when it fails. */
interface LocationServer {
    suspend fun agree(): LocationAnswer
    suspend fun read(after: Int): LocationAnswer
    suspend fun send(session: String, signal: Signal)
    suspend fun revoke()
}

class LocationApi(private val api: MemberApi, private val connection: String,
    private val io: CoroutineDispatcher = Dispatchers.IO) : LocationServer {
    override suspend fun agree() = answer(post("consent", about().put("consent", true)))

    override suspend fun read(after: Int) = answer(withContext(io) {
        api.get("/location/session", mapOf("connectionId" to connection, "after" to after.toString()))
    })

    override suspend fun send(session: String, signal: Signal) {
        val (kind, payload) = when (signal) {
            is Description -> "description" to JSONObject().put("type", if (signal.offer) "offer" else "answer").put("sdp", signal.sdp)
            is Candidate -> "candidate" to JSONObject().put("candidate", signal.text).put("sdpMid", signal.mid ?: JSONObject.NULL)
                .put("sdpMLineIndex", signal.line ?: JSONObject.NULL).put("usernameFragment", signal.fragment ?: JSONObject.NULL)
            CandidatesDone -> "end-of-candidates" to JSONObject()
        }
        post("signal", about().put("sessionId", session).put("kind", kind).put("payload", payload))
    }

    override suspend fun revoke() { post("revoke", about()) }

    private fun about() = JSONObject().put("connectionId", connection)

    private suspend fun post(path: String, body: JSONObject) =
        withContext(io) { api.send("POST", "/location/$path", body, UUID.randomUUID().toString()) }

    private fun answer(body: JSONObject): LocationAnswer = try {
        require(body.getString("connectionId") == connection)
        val consent = body.getJSONObject("consent")
        val session = if (body.isNull("session")) null else body.getJSONObject("session")
        LocationAnswer(consent.getBoolean("actorConsented"), consent.getLong("freshForSeconds") * 1000,
            session?.let { session(it, Instant.parse(body.getString("serverTime"))) })
    } catch (_: JSONException) { throw invalid() }
    catch (_: IllegalArgumentException) { throw invalid() }
    catch (_: DateTimeParseException) { throw invalid() }

    // Without the cause, whose text can quote the answer.
    private fun invalid() = MemberFailure("INVALID_RESPONSE", 200)

    private fun session(row: JSONObject, serverTime: Instant): LocationSession? {
        when (row.getString("status")) {
            "pending", "active" -> {}
            "revoked", "expired" -> return null
            else -> throw IllegalArgumentException()
        }
        val own = row.getString("participantProof")
        val peer = row.getString("expectedPeerProof")
        // Two equal proofs would let the other side answer with ours.
        require(proof.matches(own) && proof.matches(peer) && own != peer)
        return LocationSession(UUID.fromString(row.getString("id")).toString(), when (row.getString("role")) {
            "offerer" -> true
            "answerer" -> false
            else -> throw IllegalArgumentException()
        }, own, peer, relay(row), Duration.between(serverTime, Instant.parse(row.getString("expiresAt"))).toMillis(),
            serverTime.toEpochMilli(), row.getJSONArray("signals").rows { it.getInt("sequence") to signal(it) }.sortedBy { it.first })
    }

    private fun relay(row: JSONObject): Relay? {
        if (row.isNull("iceServers") || row.optString("iceTransportPolicy") != "relay") return null
        return row.getJSONArray("iceServers").rows { server ->
            val urls = server.getJSONArray("urls")
            RelayServer(List(urls.length()) { urls.getString(it) }.also { require(it.isNotEmpty()) },
                server.getString("username"), server.getString("credential"))
        }.takeIf { it.isNotEmpty() }?.let { Relay(it) }
    }

    private fun signal(row: JSONObject): Signal {
        val payload = row.getJSONObject("payload")
        fun optional(name: String) = if (payload.isNull(name)) null else payload.getString(name)
        return when (row.getString("kind")) {
            "description" -> Description(when (payload.getString("type")) {
                "offer" -> true
                "answer" -> false
                else -> throw IllegalArgumentException()
            }, payload.getString("sdp"))
            "candidate" -> Candidate(payload.getString("candidate"), optional("sdpMid"),
                if (payload.isNull("sdpMLineIndex")) null else payload.getInt("sdpMLineIndex"), optional("usernameFragment"))
            "end-of-candidates" -> CandidatesDone
            else -> throw IllegalArgumentException()
        }
    }

    private fun <T> JSONArray.rows(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }

    private companion object { val proof = Regex("[A-Za-z0-9_-]{43}") }
}
