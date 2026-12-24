package org.example.patchwork.shell.location

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject

/** Time that only passes when a test says so. Work that waits for it runs inside [advance]. */
class HandClock : LocationClock {
    private var time = 1_000L
    private val waiting = mutableListOf<Pair<Long, Continuation<Unit>>>()
    override fun now() = time
    override suspend fun pause(millis: Long) = suspendCancellableCoroutine { waiting += time + millis to it }
    fun advance(millis: Long) {
        val until = time + millis
        while (true) {
            val next = waiting.filter { it.first <= until }.minByOrNull { it.first } ?: break
            waiting -= next
            time = maxOf(time, next.first)
            next.second.resume(Unit)
        }
        time = until
    }
    /** Time that passes while the app waits for something else. */
    fun skip(millis: Long) { time += millis }
}

// Every value that must stay in memory, so a test can look for it elsewhere.
const val SESSION = "83111111-1111-4111-8111-111111111111"
const val OWN_PROOF = "canary-own-proof-00000000000000000000000000"
const val PEER_PROOF = "canary-peer-proof-0000000000000000000000000"
const val CREDENTIAL = "canary-relay-credential"
const val USERNAME = "canary-relay-username"
const val CANARY_SDP = "v=0\r\ns=canary-description\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
const val CANARY_RELAYED = "candidate:1 1 udp 1 192.0.2.7 4000 typ relay raddr 0.0.0.0 rport 0 canary-candidate"
val canaries = listOf(SESSION, "canary")

fun relay() = Relay(listOf(RelayServer(listOf("turn:relay.example.test:3478"), USERNAME, CREDENTIAL)))
fun session(offers: Boolean = true, relay: Relay? = relay(), id: String = SESSION, life: Long = SESSION_MILLIS,
    signals: List<Pair<Int, Signal>> = emptyList()) = LocationSession(id, offers, OWN_PROOF, PEER_PROOF, relay, life, signals)
fun answered(session: LocationSession?, agreed: Boolean = true) = LocationAnswer(agreed, CONSENT_MILLIS, session)
fun description(offer: Boolean, sdp: String = CANARY_SDP) = Description(offer, sdp)
fun candidate(text: String = CANARY_RELAYED) = Candidate(text, "0", 0, null)
fun proof(value: String = PEER_PROOF) = JSONObject().put("kind", "auth").put("proof", value).toString()
fun location(latitude: Any = 1.25, longitude: Any = -31.5, at: Any = "2026-12-24T12:00:00.000Z") = JSONObject()
    .put("kind", "location").put("latitude", latitude).put("longitude", longitude).put("capturedAt", at).toString()

class HandServer : LocationServer {
    val calls = mutableListOf<String>()
    val sent = mutableListOf<Signal>()
    var answer = answered(null)
    var failure: MemberFailure? = null
    var sendFailure: MemberFailure? = null
    var revokeFailure: MemberFailure? = null
    /** Holds back the answers to these calls until it is completed. */
    var agreeing: CompletableDeferred<Unit>? = null
    var revoking: CompletableDeferred<Unit>? = null
    private fun reply(): LocationAnswer { failure?.let { throw it }; return answer }
    override suspend fun agree(): LocationAnswer { calls += "agree"; agreeing?.await(); return reply() }
    override suspend fun read(after: Int): LocationAnswer { calls += "read"; return reply() }
    override suspend fun send(session: String, signal: Signal) { sendFailure?.let { throw it }; sent += signal }
    override suspend fun revoke() { calls += "revoke"; revoking?.await(); revokeFailure?.let { throw it } }
    val revokes get() = calls.count { it == "revoke" }
}

class HandPeer(val relay: Relay, val offers: Boolean, val events: PeerEvents) : LocationPeer {
    val accepted = mutableListOf<Description>()
    val candidates = mutableListOf<Candidate>()
    val said = mutableListOf<String>()
    var closed = 0
    override fun accept(description: Description) { accepted += description }
    override fun add(candidate: Candidate) { candidates += candidate }
    override fun send(text: String) { said += text }
    override fun close() { closed++ }
}

class HandPeers : PeerFactory {
    val made = mutableListOf<HandPeer>()
    override fun connect(relay: Relay, offers: Boolean, events: PeerEvents) = HandPeer(relay, offers, events).also { made += it }
}

fun handScope() = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
