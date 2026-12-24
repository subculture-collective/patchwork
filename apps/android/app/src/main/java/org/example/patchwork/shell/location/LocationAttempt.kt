package org.example.patchwork.shell.location

import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Both people must agree within two minutes; the server then gives them five. */
const val SESSION_MILLIS = 5 * 60 * 1000L
const val CONSENT_MILLIS = 2 * 60 * 1000L
/** A relay that is down or refuses the credentials reports nothing, so waiting must end. */
const val CONNECT_MILLIS = 25 * 1000L
/** The server allows 120 reads a minute for one network address, and two people can share one. */
const val POLL_MILLIS = 2000L
const val CONNECTING_POLL_MILLIS = 1000L
const val MESSAGE_CHARACTERS = 2048

/** [now] is a clock that only runs forward, also while the phone sleeps. It is never the time of day. */
interface LocationClock {
    fun now(): Long
    suspend fun pause(millis: Long)
}

/** One connection to the other person. After [close] it reports nothing. */
interface LocationPeer {
    /** Sets the other side's description and, when it is an offer, answers it. */
    fun accept(description: Description)
    fun add(candidate: Candidate)
    fun send(text: String)
    fun close()
}

/** What a [LocationPeer] reports, always on the thread the attempt runs on. */
interface PeerEvents {
    fun described(description: Description)
    fun found(candidate: Candidate)
    fun gathered()
    /** The other side's description is set, so its candidates can be added. */
    fun accepted()
    fun opened()
    /** [text] is null for a message that was not text or was far too long. */
    fun said(text: String?)
    /** The other side opened a channel that does not belong to this exchange. */
    fun unexpected()
    fun closed()
    fun lost()
    fun failed()
}

fun interface PeerFactory {
    /** Starts to connect through [relay] and by no other way. The side that [offers] speaks first. */
    fun connect(relay: Relay, offers: Boolean, events: PeerEvents): LocationPeer
}

enum class Phase { IDLE, AGREEING, WAITING, CONNECTING, CONFIRMED, ENDED }

enum class Ending {
    STOPPED,
    /** The screen was left, the app went to the background or the phone was locked. */
    LEFT,
    /** There is no relay. */
    UNAVAILABLE,
    /** Patchwork is paused. */
    PAUSED,
    /** The server does not allow this connection to share. It does not say why, and neither does the app. */
    NOT_ALLOWED,
    OFFLINE, NOBODY_CAME, SESSION_OVER, EXPIRED, TIMED_OUT, INTERRUPTED, FAILED, INVALID_DATA
}

class SharedLocation(val latitude: Double, val longitude: Double, val capturedAt: String)

/** [receivedAge] is how many seconds old the received location is. */
class LocationState(val phase: Phase = Phase.IDLE, val secondsLeft: Long? = null, val received: SharedLocation? = null,
    val receivedAge: Long = 0, val own: OwnSharing = OwnSharing(), val ending: Ending? = null) {
    val running get() = phase != Phase.IDLE && phase != Phase.ENDED
}

/**
 * One attempt to share, from the press on "Start" until it ends, by the rules in ADR-0007. It ends once and for
 * good: another press makes another attempt. So nothing that arrives late can touch a later one.
 *
 * Everything here runs on one thread. [scope] must outlive the screen, so that the server hears about the end.
 * [used] holds the sessions this phone has already taken part in.
 */
class LocationAttempt(private val server: LocationServer, private val peers: PeerFactory, positions: PositionSource,
    private val clock: LocationClock, private val scope: CoroutineScope, private val used: MutableSet<String>,
    private val show: (LocationState) -> Unit) {
    /** What the server knows of this person's agreement. While it is OPEN, [begin] is still waiting to find out. */
    private enum class Agreement { OPEN, NONE, GIVEN }
    private val work = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
    private val settled = CompletableDeferred<Unit>()
    private var agreement = Agreement.OPEN
    private var phase = Phase.AGREEING
    private val over get() = phase == Phase.ENDED
    private var agreedUntil = Long.MAX_VALUE
    private var connectUntil = Long.MAX_VALUE
    private var sessionUntil = Long.MAX_VALUE

    private var session: LocationSession? = null
    private var peer: LocationPeer? = null
    private var received: SharedLocation? = null
    private var receivedAt = 0L
    /** The server's time of day less [clock], from the answer that took the least time. */
    private var serverAhead = Long.MAX_VALUE
    private val own: PositionSharing = PositionSharing(positions, clock, { !late() && phase == Phase.CONFIRMED }, ::send, ::report)
    private val outgoing = Channel<Signal>(Channel.UNLIMITED)
    private val early = mutableListOf<Candidate>()
    private var lastSignal = 0
    private var described = false
    private var accepted = false
    private var proofSent = false
    private var peerProved = false

    /** Gives this person's agreement and waits for the other's. The end of an [earlier] attempt reaches the server first. */
    fun begin(earlier: LocationAttempt?) {
        report()
        scope.launch {
            // The server ends whatever the connection has at that moment, which must not be this attempt.
            earlier?.settled?.await()
            if (over) {
                settled.complete(Unit)
                return@launch
            }
            val asked = clock.now()
            val answer = try { server.agree() } catch (failure: MemberFailure) {
                val ending = failure.ending ?: Ending.FAILED
                // Without a clear no, the server may have stored the agreement.
                val stored = !failure.clear && ending != Ending.UNAVAILABLE && ending != Ending.PAUSED
                agreement = if (stored) Agreement.GIVEN else Agreement.NONE
                if (over) takeBack() else end(ending)
                return@launch
            }
            agreement = Agreement.GIVEN
            if (over) {
                takeBack()
                return@launch
            }
            agreedUntil = asked + answer.freshMillis.coerceAtMost(CONSENT_MILLIS)
            phase = Phase.WAITING
            take(answer, asked)
            if (over) return@launch
            work.launch { countDown() }
            work.launch { poll() }
        }
    }

    /** Ends this attempt and clears everything it held. */
    fun end(why: Ending) = end(why, tell = true)

    private fun end(why: Ending, tell: Boolean) {
        if (over) return
        phase = Phase.ENDED
        own.clear()
        peer?.close()
        peer = null
        session = null
        received = null
        early.clear()
        outgoing.cancel()
        show(LocationState(Phase.ENDED, ending = why))
        when {
            // [begin] goes on: a later attempt must also wait for the end of an earlier one, and an agreement
            // is taken back when it is known whether it arrived.
            agreement == Agreement.OPEN -> {}
            tell -> takeBack()
            else -> settled.complete(Unit)
        }
        work.cancel()
    }

    private fun takeBack() {
        if (agreement == Agreement.NONE) {
            settled.complete(Unit)
            return
        }
        scope.launch {
            // If this gets lost, the server still ends the session after five minutes.
            try { server.revoke() } catch (_: MemberFailure) {} finally { settled.complete(Unit) }
        }
    }

    /**
     * Starts to send this person's own position, which agreeing to the connection does not do. Says whether the phone
     * must first ask for the permission; [answered] then goes on.
     */
    fun share() = own.start()
    fun answered() = own.answered()
    /** Stops sending and keeps the connection. */
    fun stopSharing() { if (!over) own.stop() }

    /** Only [own] calls this, right after it has asked whether both proofs are in place and time is left. */
    private fun send(location: SharedLocation) {
        peer?.send(JSONObject().put("kind", "location").put("latitude", location.latitude)
            .put("longitude", location.longitude).put("capturedAt", location.capturedAt).toString())
    }

    private fun report() = show(LocationState(phase, when (phase) {
        Phase.WAITING -> agreedUntil
        Phase.CONNECTING, Phase.CONFIRMED -> sessionUntil
        else -> null
    }?.let { ((it - clock.now()).coerceAtLeast(0) + 999) / 1000 }, received, age(), own.state))

    /** By the other side's time or by how long it has been here, whichever says that it is older. */
    private fun age(): Long {
        val taken = Instant.parse((received ?: return 0).capturedAt).epochSecond
        return maxOf((clock.now() - receivedAt) / 1000, (clock.now() + serverAhead) / 1000 - taken)
    }

    /** Ends the attempt if its time is up. Says whether it is over, for whatever reason. */
    private fun late(): Boolean {
        val now = clock.now()
        when {
            over -> {}
            phase == Phase.WAITING && now >= agreedUntil -> end(Ending.NOBODY_CAME)
            now >= sessionUntil -> end(Ending.EXPIRED)
            phase == Phase.CONNECTING && now >= connectUntil -> end(Ending.TIMED_OUT)
        }
        return over
    }

    private suspend fun countDown() {
        while (!late()) {
            own.tick()
            report()
            val next = when (phase) {
                Phase.WAITING -> agreedUntil
                Phase.CONNECTING -> minOf(connectUntil, sessionUntil)
                else -> sessionUntil
            }
            clock.pause((next - clock.now()).coerceIn(1, 1000))
        }
    }

    /** Goes on while connected too, because this is how the app learns that sharing is no longer allowed. */
    private suspend fun poll() {
        while (true) {
            clock.pause(if (phase == Phase.CONNECTING) CONNECTING_POLL_MILLIS else POLL_MILLIS)
            if (late()) return
            val asked = clock.now()
            val answer = try { server.read(lastSignal) } catch (failure: MemberFailure) { return refused(failure) }
            if (late()) return
            take(answer, asked)
            if (over) return
        }
    }

    private suspend fun post(id: String) {
        for (signal in outgoing) {
            try { server.send(id, signal) } catch (failure: MemberFailure) { return refused(failure) }
        }
    }

    /** A clear no means that the server has already ended the session. */
    private fun refused(failure: MemberFailure) = end(failure.ending ?: Ending.FAILED, tell = !failure.clear)

    /** [asked] is when the request left, so the server's time is never taken for later than it was. */
    private fun take(answer: LocationAnswer, asked: Long) {
        val next = answer.session
        if (next == null) {
            if (session != null || !answer.agreed) end(Ending.SESSION_OVER, tell = false)
            return
        }
        val mine = session
        if (mine != null && mine.id != next.id) return end(Ending.INVALID_DATA)
        sessionUntil = minOf(sessionUntil, asked + next.lifeMillis.coerceAtMost(SESSION_MILLIS))
        serverAhead = minOf(serverAhead, next.serverMillis - asked)
        if (mine == null) connect(next)
        for ((sequence, signal) in next.signals) {
            if (late()) return
            if (sequence <= lastSignal) continue
            lastSignal = sequence
            take(signal)
        }
    }

    private fun connect(next: LocationSession) {
        // One this phone has used already cannot be used again. Ending it lets the next press get a new one.
        if (!used.add(next.id)) return end(Ending.SESSION_OVER)
        val relay = next.relay ?: return end(Ending.UNAVAILABLE)
        if (late()) return
        session = next
        connectUntil = clock.now() + CONNECT_MILLIS
        phase = Phase.CONNECTING
        report()
        work.launch { post(next.id) }
        val made = peers.connect(relay, next.offers, events)
        if (over) made.close() else peer = made
    }

    private fun take(signal: Signal) {
        val mine = session ?: return
        when (signal) {
            is Description -> {
                // One description from the other side, of the kind its role sends, for data and nothing else.
                if (described || signal.offer == mine.offers || !signal.dataOnly) return end(Ending.INVALID_DATA)
                described = true
                peer?.accept(signal)
            }
            // Firefox can send an empty one, which the library does not accept.
            is Candidate -> if (signal.text.isNotBlank()) { if (accepted) peer?.add(signal) else early += signal }
            CandidatesDone -> {}
        }
    }

    private val events = object : PeerEvents {
        override fun described(description: Description) = now { outgoing.trySend(description) }
        // The library was told to use the relay only. Any other candidate would show this phone's address.
        override fun found(candidate: Candidate) = now { if (" typ relay" in candidate.text) outgoing.trySend(candidate) }
        override fun gathered() = now { outgoing.trySend(CandidatesDone) }
        override fun accepted() = now {
            accepted = true
            early.forEach { peer?.add(it) }
            early.clear()
        }
        override fun opened() = now {
            val proof = session?.ownProof
            if (proofSent || proof == null) return@now
            proofSent = true
            peer?.send(JSONObject().put("kind", "auth").put("proof", proof).toString())
            confirm()
        }
        override fun said(text: String?) = now { hear(text) }
        override fun unexpected() = now { end(Ending.INVALID_DATA) }
        // The other person stopped, or never got as far as starting.
        override fun closed() = now { end(if (phase == Phase.CONFIRMED) Ending.STOPPED else Ending.INTERRUPTED) }
        override fun lost() = now { end(Ending.INTERRUPTED) }
        override fun failed() = now { end(Ending.FAILED) }

        private inline fun now(act: () -> Unit) { if (!late()) act() }
    }

    private fun confirm() {
        if (!proofSent || !peerProved) return
        phase = Phase.CONFIRMED
        report()
    }

    /** The proof first and once, then locations. Anything else ends the attempt. */
    private fun hear(text: String?) {
        val message = text?.takeIf { it.length <= MESSAGE_CHARACTERS }?.let(::parse)
        val location = message?.let(::location)
        when {
            message == null -> end(Ending.INVALID_DATA)
            !peerProved && proves(message) -> {
                peerProved = true
                confirm()
            }
            phase == Phase.CONFIRMED && location != null -> {
                received = location
                receivedAt = clock.now()
                report()
            }
            else -> end(Ending.INVALID_DATA)
        }
    }

    private fun proves(message: JSONObject): Boolean {
        val expected = session?.peerProof ?: return false
        val proof = message.opt("proof") as? String ?: return false
        return message.isOnly("auth", "proof") && MessageDigest.isEqual(proof.toByteArray(), expected.toByteArray())
    }
}

/** The server said no and stored nothing. "Too many requests" says nothing about the session. */
private val MemberFailure.clear get() = status in 400..499 && status != 429

/** The end that a refusal means, or null when it does not say. */
private val MemberFailure.ending: Ending? get() = when {
    code == "LOCATION_RELAY_UNAVAILABLE" -> Ending.UNAVAILABLE
    code == "LOCATION_EXCHANGE_DISABLED" || code == "MAINTENANCE_MODE_ACTIVE" -> Ending.PAUSED
    code == "LOCATION_SESSION_UNAVAILABLE" || code == "LOCATION_SESSION_ALREADY_USED" -> Ending.SESSION_OVER
    code == "OFFLINE" -> Ending.OFFLINE
    clear -> Ending.NOT_ALLOWED
    else -> null
}

private val Description.dataOnly get() =
    sdp.lineSequence().filter { it.startsWith("m=") }.toList().let { it.size == 1 && it[0].startsWith("m=application ") }

private fun parse(text: String): JSONObject? = try {
    val reader = JSONTokener(text)
    (reader.nextValue() as? JSONObject)?.takeIf { reader.nextClean() == '\u0000' }
} catch (_: JSONException) { null }

private fun JSONObject.isOnly(kind: String, vararg fields: String) =
    opt("kind") == kind && keys().asSequence().toSet() == setOf("kind", *fields)

private fun location(message: JSONObject): SharedLocation? {
    if (!message.isOnly("location", "latitude", "longitude", "capturedAt")) return null
    val latitude = (message.opt("latitude") as? Number)?.toDouble()?.takeIf { it in -90.0..90.0 } ?: return null
    val longitude = (message.opt("longitude") as? Number)?.toDouble()?.takeIf { it in -180.0..180.0 } ?: return null
    val capturedAt = message.opt("capturedAt") as? String ?: return null
    try { Instant.parse(capturedAt) } catch (_: DateTimeParseException) { return null }
    return SharedLocation(latitude, longitude, capturedAt)
}
