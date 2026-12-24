package org.example.patchwork.shell.location

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlinx.coroutines.CompletableDeferred
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The rules of ADR-0007 for one attempt, without a phone, a network or WebRTC. */
class LocationAttemptTest {
    private val clock = HandClock()
    private val server = HandServer()
    private val peers = HandPeers()
    private val positions = HandPositions(clock)
    private val scope = handScope()
    private val used = mutableSetOf<String>()
    private val states = mutableListOf<LocationState>()
    private val state get() = states.last()
    private val peer get() = peers.made.last()

    private fun attempt(earlier: LocationAttempt? = null, on: HandServer = server) =
        LocationAttempt(on, peers, positions, clock, scope, used) { states += it }.also { it.begin(earlier) }
    /** Up to the point where both sides know the channel. */
    private fun connecting(offers: Boolean = true, life: Long = SESSION_MILLIS): LocationAttempt {
        server.answer = answered(session(offers, life = life))
        return attempt().also { assertEquals(Phase.CONNECTING, state.phase) }
    }
    private fun confirmed() = connecting().also {
        peer.events.opened()
        peer.events.said(proof())
        assertEquals(Phase.CONFIRMED, state.phase)
    }
    private fun ended(why: Ending, revokes: Int = 1) {
        assertEquals(Phase.ENDED, state.phase)
        assertEquals(why, state.ending)
        assertNull(state.received)
        assertNull(state.secondsLeft)
        assertNull(state.own.sent)
        assertEquals(Sharing.OFF, state.own.sharing)
        assertTrue("the phone's listener after $why", positions.listeners.all { it.removed == 1 })
        assertTrue(peers.made.all { it.closed == 1 })
        assertEquals("revokes after $why", revokes, server.revokes)
        // Nothing goes on, whatever still arrives.
        val shown = states.size
        val calls = server.calls.size
        val sent = server.sent.size
        peers.made.forEach {
            val said = it.said.size
            it.events.opened()
            it.events.said(proof())
            it.events.found(candidate())
            it.events.failed()
            positions.find()
            assertEquals(said, it.said.size)
        }
        clock.advance(SESSION_MILLIS * 2)
        assertEquals(shown, states.size)
        assertEquals(calls, server.calls.size)
        assertEquals(sent, server.sent.size)
    }
    /** Runs [check] as if it were a test of its own. */
    private fun each(check: LocationAttemptTest.() -> Unit) = LocationAttemptTest().check()

    @Test fun oneSideOffersAndBothProveThemselvesBeforeALocationPasses() {
        val attempt = attempt()
        assertEquals(listOf(Phase.AGREEING, Phase.WAITING), states.map { it.phase }.distinct())
        assertEquals(120L, state.secondsLeft)
        assertTrue(peers.made.isEmpty())

        server.answer = answered(session())
        clock.advance(POLL_MILLIS)
        assertEquals(Phase.CONNECTING, state.phase)
        assertEquals(300L, state.secondsLeft)
        assertTrue(peer.offers)
        assertEquals(CREDENTIAL, peer.relay.servers.single().credential)

        peer.events.described(description(true))
        peer.events.found(candidate())
        peer.events.gathered()
        assertTrue((server.sent[0] as Description).offer)
        assertEquals(CANARY_RELAYED, (server.sent[1] as Candidate).text)
        assertSame(CandidatesDone, server.sent[2])

        // A candidate waits until the other side's description is in place.
        server.answer = answered(session(signals = listOf(1 to candidate(), 2 to description(false), 3 to CandidatesDone)))
        clock.advance(CONNECTING_POLL_MILLIS)
        assertFalse(peer.accepted.single().offer)
        assertTrue(peer.candidates.isEmpty())
        peer.events.accepted()
        assertEquals(1, peer.candidates.size)
        // A signal that the server repeats counts once.
        clock.advance(CONNECTING_POLL_MILLIS)
        assertEquals(1, peer.accepted.size)

        assertFalse(attempt.share())
        assertTrue(peer.said.isEmpty())
        peer.events.opened()
        assertEquals(OWN_PROOF, JSONObject(peer.said.single()).getString("proof"))
        assertEquals(Phase.CONNECTING, state.phase)
        assertFalse(attempt.share())
        assertTrue(positions.listeners.isEmpty())
        peer.events.said(proof())
        assertEquals(Phase.CONFIRMED, state.phase)
        // Agreeing to the connection does not send anything either.
        clock.advance(1)
        positions.find()
        assertEquals(1, peer.said.size)
        assertFalse(attempt.share())
        clock.advance(1)
        positions.find()
        assertEquals("location", JSONObject(peer.said.last()).getString("kind"))
        peer.events.said(location())
        assertEquals(1.25, state.received!!.latitude, 0.0)

        attempt.end(Ending.STOPPED)
        ended(Ending.STOPPED)
    }

    @Test fun theOtherSideAnswersTheOffer() {
        server.answer = answered(session(offers = false, signals = listOf(1 to description(true))))
        attempt()
        assertFalse(peer.offers)
        assertTrue(peer.accepted.single().offer)
        // The proof may arrive before this side's channel says that it is open.
        peer.events.said(proof())
        assertEquals(Phase.CONNECTING, state.phase)
        peer.events.opened()
        peer.events.opened()
        assertEquals(1, peer.said.size)
        assertEquals(Phase.CONFIRMED, state.phase)
    }

    @Test fun nothingConnectsWithoutARelay() {
        server.answer = answered(session(relay = null))
        attempt()
        assertTrue(peers.made.isEmpty())
        ended(Ending.UNAVAILABLE)
        each {
            server.failure = MemberFailure("LOCATION_RELAY_UNAVAILABLE", 503)
            attempt()
            assertTrue(peers.made.isEmpty())
            // The server refused before it stored anything.
            ended(Ending.UNAVAILABLE, revokes = 0)
        }
        each {
            attempt()
            server.failure = MemberFailure("LOCATION_RELAY_UNAVAILABLE", 503)
            clock.advance(POLL_MILLIS)
            assertTrue(peers.made.isEmpty())
            ended(Ending.UNAVAILABLE)
        }
    }

    @Test fun onlyRelayedCandidatesLeaveThePhone() {
        connecting()
        peer.events.found(candidate("candidate:1 1 udp 1 192.0.2.7 4000 typ host"))
        peer.events.found(candidate("candidate:1 1 udp 1 192.0.2.7 4000 typ srflx raddr 192.0.2.8 rport 1"))
        assertTrue(server.sent.isEmpty())
    }

    @Test fun anythingButTheProofFirstEndsTheAttempt() {
        val wrong = mapOf("wrong proof" to proof(OWN_PROOF), "empty proof" to proof(""), "binary" to null,
            "location first" to location(), "not JSON" to "canary", "no object" to "[1]", "empty" to "",
            "two values" to proof() + proof(), "extra field" to JSONObject(proof()).put("more", 1).toString(),
            "proof is a number" to """{"kind":"auth","proof":1}""", "no proof" to """{"kind":"auth"}""",
            "too long" to proof().padEnd(MESSAGE_CHARACTERS + 1))
        for ((name, message) in wrong) each {
            connecting()
            peer.events.opened()
            peer.events.said(message)
            assertEquals(name, Ending.INVALID_DATA, state.ending)
            ended(Ending.INVALID_DATA)
        }
    }

    @Test fun anythingButALocationAfterTheProofEndsTheAttempt() {
        val wrong = mapOf("second proof" to proof(), "binary" to null, "too far north" to location(latitude = 90.1),
            "too far west" to location(longitude = -180.1), "text for a number" to location(latitude = "1.25"),
            "no time" to location(at = "noon"), "extra field" to JSONObject(location()).put("more", 1).toString(),
            "unknown kind" to JSONObject(location()).put("kind", "future").toString(), "cut off" to location().dropLast(1),
            "too long" to location().padEnd(MESSAGE_CHARACTERS + 1))
        for ((name, message) in wrong) each {
            confirmed()
            peer.events.said(location())
            peer.events.said(message)
            assertEquals(name, Ending.INVALID_DATA, state.ending)
            ended(Ending.INVALID_DATA)
        }
        confirmed()
        peer.events.said(location().padEnd(MESSAGE_CHARACTERS))
        assertNotNull(state.received)
    }

    @Test fun signalsThatDoNotBelongEndTheAttempt() {
        val offer = 1 to description(true)
        val video = CANARY_SDP + "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        val wrong = mapOf(
            "second offer" to session(offers = false, signals = listOf(offer, 2 to description(true))),
            "answer to an answerer" to session(offers = false, signals = listOf(1 to description(false))),
            "offer to an offerer" to session(signals = listOf(offer)),
            "video" to session(offers = false, signals = listOf(1 to description(true, video))),
            "no channel" to session(offers = false, signals = listOf(1 to description(true, "v=0\r\n"))),
            "another session" to session(id = "84111111-1111-4111-8111-111111111111"))
        for ((name, next) in wrong) each {
            connecting(next.offers)
            server.answer = answered(next)
            clock.advance(CONNECTING_POLL_MILLIS)
            assertEquals(name, Ending.INVALID_DATA, state.ending)
            ended(Ending.INVALID_DATA)
        }
        connecting()
        peer.events.unexpected()
        ended(Ending.INVALID_DATA)
    }

    @Test fun aLostConnectionEndsTheAttempt() {
        val ways = listOf<Pair<PeerEvents.() -> Unit, Ending>>({ e: PeerEvents -> e.lost() } to Ending.INTERRUPTED,
            { e: PeerEvents -> e.failed() } to Ending.FAILED, { e: PeerEvents -> e.closed() } to Ending.STOPPED)
        for ((happen, why) in ways) each {
            confirmed()
            peer.events.happen()
            ended(why)
        }
        connecting()
        peer.events.closed()
        ended(Ending.INTERRUPTED)
    }

    @Test fun everyWaitHasAnEnd() {
        attempt()
        clock.advance(CONSENT_MILLIS - 1)
        assertEquals(Phase.WAITING, state.phase)
        clock.advance(1)
        ended(Ending.NOBODY_CAME)
        each {
            connecting()
            clock.advance(CONNECT_MILLIS - 1)
            assertEquals(Phase.CONNECTING, state.phase)
            clock.advance(1)
            ended(Ending.TIMED_OUT)
        }
        // By what is left of the server's time.
        each {
            server.answer = answered(session(life = 10_000))
            attempt()
            peer.events.opened()
            peer.events.said(proof())
            assertEquals(10L, state.secondsLeft)
            clock.advance(9_999)
            assertEquals(Phase.CONFIRMED, state.phase)
            clock.advance(1)
            ended(Ending.EXPIRED)
        }
        // Never longer than five minutes, even when the server says so.
        each {
            connecting(life = SESSION_MILLIS * 9)
            peer.events.opened()
            peer.events.said(proof())
            clock.advance(SESSION_MILLIS)
            ended(Ending.EXPIRED)
        }
    }

    @Test fun aSlowAnswerDoesNotLengthenTheSession() {
        server.agreeing = CompletableDeferred()
        server.answer = answered(session(life = 10_000))
        attempt()
        clock.skip(4_000)
        server.agreeing!!.complete(Unit)
        assertEquals(6L, state.secondsLeft)
        // What arrives after the end counts for nothing, even before the countdown has noticed.
        clock.skip(6_000)
        peer.events.opened()
        ended(Ending.EXPIRED)
    }

    @Test fun theServersRefusalEndsTheAttempt() {
        val refusals = mapOf(MemberFailure("LOCATION_SHARING_NOT_AUTHORIZED", 403) to (Ending.NOT_ALLOWED to 0),
            MemberFailure("AUTHENTICATION_REQUIRED", 401) to (Ending.NOT_ALLOWED to 0),
            MemberFailure("LOCATION_SESSION_UNAVAILABLE", 409) to (Ending.SESSION_OVER to 0),
            MemberFailure("LOCATION_EXCHANGE_DISABLED", 503) to (Ending.PAUSED to 1),
            MemberFailure("MAINTENANCE_MODE_ACTIVE", 503) to (Ending.PAUSED to 1),
            MemberFailure("RATE_LIMITED", 429) to (Ending.FAILED to 1),
            MemberFailure("INVALID_RESPONSE", 200) to (Ending.FAILED to 1),
            MemberFailure("OFFLINE") to (Ending.OFFLINE to 1))
        for ((failure, expected) in refusals) {
            each {
                confirmed()
                server.failure = failure
                clock.advance(POLL_MILLIS)
                ended(expected.first, expected.second)
            }
            each {
                connecting()
                server.sendFailure = failure
                peer.events.described(description(true))
                ended(expected.first, expected.second)
            }
        }
        // The other person stopped, or a block or a decision ended it.
        connecting()
        server.answer = answered(null, agreed = false)
        clock.advance(CONNECTING_POLL_MILLIS)
        ended(Ending.SESSION_OVER, revokes = 0)
    }

    @Test fun anAgreementThatMayHaveArrivedIsTakenBack() {
        val refusals = mapOf(MemberFailure("OFFLINE") to 1, MemberFailure("REQUEST_FAILED", 500) to 1,
            MemberFailure("LOCATION_SHARING_NOT_AUTHORIZED", 403) to 0, MemberFailure("LOCATION_EXCHANGE_DISABLED", 503) to 0)
        for ((failure, revokes) in refusals) each {
            server.failure = failure
            attempt()
            assertEquals(Phase.ENDED, state.phase)
            assertEquals(failure.code, revokes, server.revokes)
        }
    }

    @Test fun stoppingBeforeTheServerAnswersStillReachesIt() {
        server.agreeing = CompletableDeferred()
        server.answer = answered(session())
        attempt().end(Ending.LEFT)
        assertEquals(Ending.LEFT, state.ending)
        assertEquals(0, server.revokes)
        server.agreeing!!.complete(Unit)
        assertTrue(peers.made.isEmpty())
        ended(Ending.LEFT)
    }

    @Test fun anotherAttemptWaitsUntilTheServerKnowsTheEndOfTheLast() {
        server.revoking = CompletableDeferred()
        val first = attempt()
        first.end(Ending.STOPPED)
        val second = attempt(first)
        assertEquals(1, server.calls.count { it == "agree" })
        assertEquals(Phase.AGREEING, state.phase)
        server.revoking!!.complete(Unit)
        assertEquals(2, server.calls.count { it == "agree" })
        // A lost end does not hold it up either.
        server.revokeFailure = MemberFailure("OFFLINE")
        second.end(Ending.STOPPED)
        attempt(second)
        assertEquals(3, server.calls.count { it == "agree" })
    }

    @Test fun anAttemptStoppedWhileItWaitsDoesNotLetTheNextOnePass() {
        server.revoking = CompletableDeferred()
        val first = attempt()
        first.end(Ending.STOPPED)
        val second = attempt(first)
        second.end(Ending.STOPPED)
        attempt(second)
        // The end of the first is still on its way and would take back a new agreement.
        assertEquals(1, server.calls.count { it == "agree" })
        server.revoking!!.complete(Unit)
        assertEquals(2, server.calls.count { it == "agree" })
        assertEquals(1, server.revokes)
        assertEquals(Phase.WAITING, state.phase)
    }

    @Test fun aSessionIsUsedOnce() {
        val first = connecting()
        first.end(Ending.STOPPED)
        attempt(first)
        assertEquals(1, peers.made.size)
        ended(Ending.SESSION_OVER, revokes = 2)
    }

    @Test fun nothingSecretIsShownOrPrinted() {
        val written = ByteArrayOutputStream()
        val before = System.out to System.err
        PrintStream(written, true).use {
            System.setOut(it)
            System.setErr(it)
            try {
                connecting().let { attempt ->
                    peer.events.described(description(true))
                    peer.events.found(candidate())
                    peer.events.opened()
                    peer.events.said(proof())
                    attempt.share()
                    clock.advance(1)
                    positions.find()
                    assertEquals(2, peer.said.size)
                    peer.events.said(location(OWN_LATITUDE, OWN_LONGITUDE))
                    peer.events.said("""{"kind":"canary"}""")
                }
            } finally {
                System.setOut(before.first)
                System.setErr(before.second)
            }
        }
        ended(Ending.INVALID_DATA)
        assertEquals("", written.toString())
        val shown = states.joinToString {
            "${it.phase} ${it.secondsLeft} ${it.ending} ${it.received} ${it.receivedAge} $it ${it.own} ${it.own.sent} " +
                "${it.own.sharing} ${it.own.trouble} ${it.own.sent?.capturedAt} ${it.own.sent?.accuracyMeters}"
        }
        val held = listOf(session(), relay(), relay().servers[0], description(true), candidate(), answered(session()),
            SharedLocation(OWN_LATITUDE, OWN_LONGITUDE, "canary"), Position(OWN_LATITUDE, OWN_LONGITUDE, 1f, 1, 1)).joinToString()
        for (canary in canaries) {
            assertFalse(canary in shown)
            // An object that ends up in a text by accident gives nothing away.
            assertFalse(canary in held)
        }
    }
}
