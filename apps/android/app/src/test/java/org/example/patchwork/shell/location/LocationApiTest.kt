package org.example.patchwork.shell.location

import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LocationApiTest {
    private val connection = "81111111-1111-4111-8111-111111111111"
    private val server = ProfileServer()
    private val api = LocationApi(server.api, connection, Dispatchers.Unconfined)
    @After fun stop() = server.stop()

    private fun relayed(change: JSONObject.() -> Unit = {}) = fixture("location-session-relay").apply { getJSONObject("session").change() }
    private fun read(body: JSONObject): LocationAnswer { server.answer(body); return runBlocking { api.read(0) } }
    private fun refusal(call: suspend () -> Unit) = assertThrows(MemberFailure::class.java) { runBlocking { call() } }

    @Test fun readsASessionWithARelay() {
        val answer = read(fixture("location-session-relay"))
        assertEquals("GET /api/location/session?connectionId=$connection&after=0", server.sent().line)
        assertTrue(answer.agreed)
        assertEquals(CONSENT_MILLIS, answer.freshMillis)
        val session = answer.session!!
        assertEquals(SESSION, session.id)
        assertTrue(session.offers)
        assertEquals("A".repeat(43), session.ownProof)
        assertEquals("B".repeat(43), session.peerProof)
        assertEquals(SESSION_MILLIS, session.lifeMillis)
        assertEquals("2026-12-24T12:00:00Z", Instant.ofEpochMilli(session.serverMillis).toString())
        val relay = session.relay!!.servers.single()
        assertEquals(2, relay.urls.size)
        assertEquals("1798113960:5f1d0c7a9be24836", relay.username)
        assertEquals("KQLBwmUZAAg8PU8ggzt6/ngSGaw=", relay.credential)
    }

    @Test fun aSessionWithoutARelayOffersNoWayToConnect() {
        assertNull(read(fixture("location-session-direct")).session!!.relay)
        assertNull(read(relayed { put("iceServers", JSONArray()) }).session!!.relay)
        assertNull(read(relayed { put("iceTransportPolicy", "all") }).session!!.relay)
        assertNull(read(relayed { remove("iceTransportPolicy") }).session!!.relay)
        assertNull(read(relayed { remove("iceServers") }).session!!.relay)
        val row = fixture("location-refusals").getJSONObject("relayUnavailable")
        server.refuse(row.getString("code"), row.getInt("status"))
        val failure = refusal { api.agree() }
        assertEquals("LOCATION_RELAY_UNAVAILABLE", failure.code)
        assertEquals(503, failure.status)
    }

    @Test fun aSessionThatIsOverIsNone() {
        for (status in listOf("revoked", "expired")) assertNull(read(relayed { put("status", status) }).session)
        assertNull(read(fixture("location-session-relay").put("session", JSONObject.NULL)).session)
    }

    @Test fun timeLeftComesFromTheServersClock() {
        assertEquals(60_000L, read(fixture("location-session-relay").put("serverTime", "2026-12-24T12:04:00.000Z")).session!!.lifeMillis)
    }

    @Test fun signalsGoOutAndComeBackTheSame() {
        val sent = listOf(description(true), candidate(), CandidatesDone).map { signal ->
            server.answer(JSONObject())
            runBlocking { api.send(SESSION, signal) }
            val request = server.sent()
            assertEquals("POST /api/location/signal", request.line)
            assertNotNull(request.key)
            assertEquals(connection, request.body!!.getString("connectionId"))
            assertEquals(SESSION, request.body.getString("sessionId"))
            request.body
        }
        assertEquals(wire(JSONObject().put("candidate", CANARY_RELAYED).put("sdpMid", "0").put("sdpMLineIndex", 0)
            .put("usernameFragment", JSONObject.NULL)), wire(sent[1].getJSONObject("payload")))
        // In order of their numbers, whatever the order in the answer.
        val rows = sent.mapIndexed { i, it -> JSONObject().put("sequence", i + 1).put("kind", it.get("kind")).put("payload", it.get("payload")) }
        val signals = read(relayed { put("signals", JSONArray(rows.reversed())) }).session!!.signals
        assertEquals(listOf(1, 2, 3), signals.map { it.first })
        assertEquals(CANARY_SDP, (signals[0].second as Description).sdp)
        assertEquals(CANARY_RELAYED, (signals[1].second as Candidate).text)
        assertSame(CandidatesDone, signals[2].second)
    }

    @Test fun agreesToAndEndsThisConnectionOnly() {
        server.answer(fixture("location-session-relay"))
        runBlocking { api.agree() }
        server.sent().let {
            assertEquals("POST /api/location/consent", it.line)
            assertEquals(wire(JSONObject().put("connectionId", connection).put("consent", true)), wire(it.body))
        }
        server.answer(JSONObject())
        runBlocking { api.revoke() }
        server.sent().let {
            assertEquals("POST /api/location/revoke", it.line)
            assertEquals(wire(JSONObject().put("connectionId", connection)), wire(it.body))
        }
    }

    @Test fun anAnswerItCannotTrustIsRefusedWithoutQuotingIt() {
        val wrong = listOf(
            fixture("location-session-relay").put("connectionId", "82111111-1111-4111-8111-111111111111"),
            relayed { put("status", "canary") }, relayed { put("role", "canary") }, relayed { put("id", "canary") },
            relayed { put("participantProof", "canary") }, relayed { put("expectedPeerProof", getString("participantProof")) },
            relayed { put("expiresAt", "canary") }, relayed { put("iceServers", "canary") },
            relayed { getJSONArray("iceServers").getJSONObject(0).put("urls", JSONArray()) },
            relayed { getJSONArray("iceServers").getJSONObject(0).remove("credential") },
            relayed { put("signals", JSONArray().put(JSONObject().put("sequence", 1).put("kind", "canary").put("payload", JSONObject()))) },
            relayed { put("signals", JSONArray().put(JSONObject().put("sequence", 1).put("kind", "description")
                .put("payload", JSONObject().put("type", "rollback").put("sdp", "canary")))) })
        wrong.forEachIndexed { i, body ->
            server.answer(body)
            val failure = refusal { api.read(0) }
            assertEquals("case $i", "INVALID_RESPONSE", failure.code)
            assertNull(failure.cause)
            assertFalse(failure.stackTraceToString().contains("canary"))
        }
    }
}
