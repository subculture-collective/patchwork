package org.example.patchwork.shell.location

import org.junit.Assert.*
import org.junit.Test

class LocationViewModelTest {
    private val server = HandServer()
    private val peers = HandPeers()
    private val asked = mutableListOf<String>()
    private val clock = HandClock()
    private val positions = HandPositions(clock)
    private val model = LocationViewModel(peers, positions, clock, handScope()) { asked += it; server }
    private val here = LocationTarget("connection-1", "@helper.example.test")

    @Test fun onlyAPressStartsAnything() {
        model.start()
        model.open(here)
        assertEquals(Phase.IDLE, model.state.phase)
        assertTrue(server.calls.isEmpty())
        model.start()
        // A second press while one runs is not another agreement.
        model.start()
        assertEquals(listOf("agree"), server.calls)
        assertEquals(listOf("connection-1"), asked)
        model.leave()
        assertEquals(Ending.LEFT, model.state.ending)
        assertEquals(listOf("agree", "revoke"), server.calls)
        // Coming back changes nothing.
        model.leave()
        assertEquals(2, server.calls.size)
        model.start()
        assertEquals(listOf("agree", "revoke", "agree"), server.calls)
    }

    @Test fun leavingAndSigningOutClearEverything() {
        server.answer = answered(session())
        model.open(here)
        model.start()
        peers.made[0].events.opened()
        peers.made[0].events.said(proof())
        assertFalse(model.share())
        clock.advance(1_000)
        positions.find()
        assertEquals(2, peers.made[0].said.size)
        assertNotNull(model.state.own.sent)
        peers.made[0].events.said(location())
        assertNotNull(model.state.received)
        model.close()
        assertEquals(1, peers.made[0].closed)
        assertEquals(1, server.revokes)
        assertEquals(Phase.IDLE, model.state.phase)
        assertNull(model.state.received)
        assertNull(model.state.own.sent)
        assertEquals(0, positions.listening)
        assertNull(model.target)

        server.answer = answered(null)
        model.open(here)
        model.start()
        assertTrue(model.state.running)
        androidx.lifecycle.ViewModelStore().run {
            put("location", model)
            clear() // What a sign-out does.
        }
        assertEquals(2, server.revokes)
        assertNull(model.target)
    }

    @Test fun anAnswerToTheQuestionOfAnEarlierAttemptCountsForNothing() {
        fun confirm(id: String) {
            server.answer = answered(session(id = id))
            model.start()
            peers.made.last().events.opened()
            peers.made.last().events.said(proof())
            assertEquals(Phase.CONFIRMED, model.state.phase)
        }
        assertFalse(model.share())
        positions.allowed = Precision.NONE
        model.open(here)
        confirm(SESSION)
        assertTrue(model.share())
        model.stop()
        confirm("84111111-1111-4111-8111-111111111111")
        positions.allowed = Precision.EXACT
        model.answered()
        assertEquals(0, positions.listeners.size)
        assertEquals(Sharing.OFF, model.state.own.sharing)
    }
}
