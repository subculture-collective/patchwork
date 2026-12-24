package org.example.patchwork.shell.location

import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** What this phone sends of its own position, in every order of events, without a phone. */
class PositionSharingTest {
    private val clock = HandClock()
    private val server = HandServer()
    private val peers = HandPeers()
    private val positions = HandPositions(clock)
    private val states = mutableListOf<LocationState>()
    private val own get() = states.last().own
    private val attempt = LocationAttempt(server, peers, positions, clock, handScope(), mutableSetOf()) { states += it }
    private val sent get() = peers.made.single().said.drop(1).map(::JSONObject)

    private fun confirm(life: Long = SESSION_MILLIS) {
        server.answer = answered(session(life = life))
        attempt.begin(null)
        peers.made.single().events.opened()
        peers.made.single().events.said(proof())
        assertEquals(Phase.CONFIRMED, states.last().phase)
    }
    /** Confirmed, with the button pressed and the phone listening. */
    private fun sharing() {
        confirm()
        assertFalse(attempt.share())
        clock.advance(1_000)
        assertEquals(Sharing.LOOKING, own.sharing)
        assertEquals(1, positions.listening)
    }
    private fun stopped(why: Trouble?) {
        assertEquals(why, own.trouble)
        assertEquals(Sharing.OFF, own.sharing)
        assertEquals(0, positions.listening)
        assertTrue(positions.listeners.all { it.removed == 1 })
        // The connection stays, and what still arrives is not sent.
        assertEquals(Phase.CONFIRMED, states.last().phase)
        val before = sent.size
        clock.advance(1_000)
        positions.find()
        positions.listeners.toList().forEach { it.off() }
        assertEquals(before, sent.size)
        assertEquals(why, own.trouble)
    }
    private fun each(check: PositionSharingTest.() -> Unit) = PositionSharingTest().check()

    @Test fun aGoodPositionGoesOutInTheAgreedFormAndNothingElse() {
        sharing()
        positions.find(age = 500)
        val message = sent.single()
        assertEquals(setOf("kind", "latitude", "longitude", "capturedAt"), message.keys().asSequence().toSet())
        assertEquals("location", message.getString("kind"))
        assertEquals(OWN_LATITUDE, message.getDouble("latitude"), 0.0)
        assertEquals(OWN_LONGITUDE, message.getDouble("longitude"), 0.0)
        // When the phone was there, not when it was sent: the clock began at one second and the position is half one old.
        assertEquals("2026-12-24T12:00:01.500Z", message.getString("capturedAt"))
        assertEquals(Sharing.SENDING, own.sharing)
        assertEquals("2026-12-24T12:00:01.500Z", own.sent!!.capturedAt)
        assertEquals(9, own.sent!!.accuracyMeters)
        clock.advance(5_000)
        assertEquals(5L, own.sent!!.secondsAgo)
    }

    @Test fun onlyAPositionTakenAfterThePressAndStillFreshIsSent() {
        sharing()
        // The press was a second ago. One the phone already had, and one from that very moment, do not count.
        positions.find(age = 60_000)
        positions.find(age = 1_000)
        assertTrue(sent.isEmpty())
        clock.advance(20_000)
        positions.find(age = FRESH_MILLIS + 1)
        // From the future, by the phone's own clock.
        positions.find(age = -1)
        assertTrue(sent.isEmpty())
        positions.find(age = FRESH_MILLIS)
        assertEquals(1, sent.size)
        // The same one again is not a new one.
        clock.advance(SEND_MILLIS)
        positions.find(age = SEND_MILLIS + FRESH_MILLIS)
        assertEquals(1, sent.size)
    }

    @Test fun aPositionThatIsNotExactEnoughIsNotSent() {
        sharing()
        for (accuracy in listOf(null, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, ACCURATE_METERS + 0.1f, 2_000f))
            positions.find(accuracy = accuracy)
        positions.find(latitude = Double.NaN)
        positions.find(longitude = 180.1)
        assertTrue(sent.isEmpty())
        assertEquals(Sharing.LOOKING, own.sharing)
        positions.find(accuracy = ACCURATE_METERS)
        assertEquals(1, sent.size)
    }

    @Test fun nothingIsSentFasterThanEveryTenSecondsAlsoWhenStartedAgain() {
        sharing()
        repeat(SEND_MILLIS.toInt() / 100) {
            positions.find()
            clock.advance(100)
        }
        assertEquals(1, sent.size)
        positions.find()
        assertEquals(2, sent.size)
        attempt.stopSharing()
        assertFalse(attempt.share())
        clock.advance(SEND_MILLIS - 1)
        positions.find()
        assertEquals(2, sent.size)
        assertEquals(Sharing.LOOKING, own.sharing)
        clock.advance(1)
        positions.find()
        assertEquals(3, sent.size)
    }

    @Test fun oneConnectionSendsALimitedNumber() {
        sharing()
        repeat(SENDS_AT_MOST - 1) {
            positions.find()
            clock.advance(SEND_MILLIS)
        }
        // Starting again does not count from the beginning.
        attempt.stopSharing()
        assertFalse(attempt.share())
        clock.advance(1)
        positions.find()
        assertEquals(SENDS_AT_MOST, sent.size)
        stopped(Trouble.ENOUGH)
        assertFalse(attempt.share())
        assertEquals(SENDS_AT_MOST, sent.size)
        stopped(Trouble.ENOUGH)
    }

    @Test fun thePhoneStopsLookingAfterAMinute() {
        sharing()
        positions.find(accuracy = 80f)
        clock.advance(LOOK_MILLIS - 1_001)
        assertEquals(Sharing.LOOKING, own.sharing)
        clock.advance(1)
        stopped(Trouble.NOT_FOUND)
        assertTrue(sent.isEmpty())
        // Another press looks again.
        assertFalse(attempt.share())
        assertNull(own.trouble)
        clock.advance(1)
        positions.find()
        assertEquals(1, sent.size)
        // Also when it had found some before.
        clock.advance(SEND_MILLIS * 2 + 1_000)
        assertEquals(Sharing.LOOKING, own.sharing)
        clock.advance(LOOK_MILLIS)
        stopped(Trouble.NOT_FOUND)
    }

    @Test fun stopSendingKeepsTheConnectionAndNeedsAnotherPress() {
        sharing()
        positions.find()
        attempt.stopSharing()
        stopped(null)
        assertNotNull(own.sent)
        assertEquals(0, server.revokes)
        clock.advance(SEND_MILLIS)
        positions.find()
        assertEquals(1, sent.size)
        assertEquals(1, positions.listeners.size)
    }

    @Test fun onlyTheExactPermissionSends() {
        for ((allowed, why) in listOf(Precision.APPROXIMATE to Trouble.APPROXIMATE, Precision.NONE to Trouble.REFUSED)) each {
            confirm()
            positions.allowed = allowed
            assertTrue(attempt.share())
            assertTrue(positions.listeners.isEmpty())
            attempt.answered()
            assertEquals(why, own.trouble)
            assertTrue(positions.listeners.isEmpty())
            assertEquals(Phase.CONFIRMED, states.last().phase)
            // It can be tried again, and only this press asks.
            attempt.answered()
            assertTrue(attempt.share())
            assertNull(own.trouble)
            positions.allowed = Precision.EXACT
            attempt.answered()
            clock.advance(1)
            positions.find()
            assertEquals(1, sent.size)
        }
    }

    @Test fun aPermissionTakenAwayStopsItAtOnce() {
        for ((allowed, why) in listOf(Precision.APPROXIMATE to Trouble.APPROXIMATE, Precision.NONE to Trouble.TAKEN_AWAY)) {
            // Noticed by the next position,
            each {
                sharing()
                positions.allowed = allowed
                positions.find()
                assertTrue(sent.isEmpty())
                stopped(why)
            }
            // and within a second without one.
            each {
                sharing()
                positions.find()
                positions.allowed = allowed
                clock.advance(1_000)
                stopped(why)
            }
        }
        // Between the look at the permission and the listening.
        confirm()
        val fading = object : PositionSource {
            var looks = 0
            override fun allowed() = if (looks++ == 0) Precision.EXACT else Precision.NONE
            override fun listen(found: (Position) -> Unit, off: () -> Unit) = null
        }
        val sharing = PositionSharing(fading, clock, { true }, { fail() }, {})
        assertFalse(sharing.start())
        assertEquals(Trouble.TAKEN_AWAY, sharing.state.trouble)
    }

    @Test fun locationTurnedOffIsSaid() {
        each {
            confirm()
            positions.available = false
            assertFalse(attempt.share())
            stopped(Trouble.SWITCHED_OFF)
        }
        each {
            sharing()
            positions.listeners.single().off()
            stopped(Trouble.SWITCHED_OFF)
        }
    }

    @Test fun everyEndTakesTheListenerAwayAndDropsWhatComesLate() {
        val ends = mapOf<String, PositionSharingTest.() -> Unit>(
            "stop" to { attempt.end(Ending.STOPPED) },
            "screen, background, lock or sign-out" to { attempt.end(Ending.LEFT) },
            "other person stopped" to { peers.made.single().events.closed() },
            "lost" to { peers.made.single().events.lost() },
            "failed" to { peers.made.single().events.failed() },
            "bad data" to { peers.made.single().events.said("{}") },
            "expiry" to { clock.advance(SESSION_MILLIS) },
            // Before the countdown has noticed, so the position itself does.
            "expiry, position first" to { clock.skip(SESSION_MILLIS); positions.find() },
            "block" to { server.failure = MemberFailure("LOCATION_SHARING_NOT_AUTHORIZED", 403); clock.advance(POLL_MILLIS) },
            "pause" to { server.failure = MemberFailure("LOCATION_EXCHANGE_DISABLED", 503); clock.advance(POLL_MILLIS) },
            "offline" to { server.failure = MemberFailure("OFFLINE"); clock.advance(POLL_MILLIS) },
            "session over" to { server.answer = answered(null, agreed = false); clock.advance(POLL_MILLIS) })
        for ((name, end) in ends) each {
            sharing()
            positions.find()
            peers.made.single().events.said(location())
            assertNotNull(states.last().received)
            end()
            assertEquals(name, Phase.ENDED, states.last().phase)
            assertEquals(name, 1, positions.listeners.single().removed)
            assertNull(name, states.last().received)
            assertNull(name, own.sent)
            val shown = states.size
            clock.advance(SEND_MILLIS)
            positions.find()
            positions.listeners.single().off()
            attempt.answered()
            attempt.stopSharing()
            assertFalse(attempt.share())
            assertEquals(name, 1, sent.size)
            assertEquals(name, 1, positions.listeners.size)
            assertEquals(name, shown, states.size)
        }
    }

    @Test fun anAnswerAboutThePermissionAfterTheEndStartsNothing() {
        confirm()
        positions.allowed = Precision.NONE
        assertTrue(attempt.share())
        attempt.end(Ending.LEFT)
        positions.allowed = Precision.EXACT
        attempt.answered()
        assertTrue(positions.listeners.isEmpty())
        each {
            confirm()
            positions.allowed = Precision.NONE
            assertTrue(attempt.share())
            attempt.stopSharing()
            positions.allowed = Precision.EXACT
            attempt.answered()
            assertTrue(positions.listeners.isEmpty())
        }
    }

    @Test fun theOtherPersonsLocationGrowsOldByAClockThatNobodySets() {
        server.time = { SERVER_START + clock.now() }
        confirm()
        peers.made.single().events.said(location(at = "2026-12-24T12:00:01Z"))
        assertEquals(0L, states.last().receivedAge)
        clock.advance(61_000)
        assertEquals(61L, states.last().receivedAge)
        // Old when it came.
        peers.made.single().events.said(location(at = "2026-12-24T11:50:02Z"))
        assertEquals(660L, states.last().receivedAge)
        // A device whose clock is ahead cannot make it younger than its time here.
        peers.made.single().events.said(location(at = "+1000000000-12-31T00:00:00Z"))
        assertEquals(0L, states.last().receivedAge)
        clock.advance(7_000)
        assertEquals(7L, states.last().receivedAge)
        peers.made.single().events.said(location(at = "-1000000000-01-01T00:00:00Z"))
        assertTrue(states.last().receivedAge > 3600)
    }
}
