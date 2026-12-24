package org.example.patchwork.shell.notifications

import java.util.UUID
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.posting.MemoryBytes
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** A phone without Google. It writes down what the real one would have been asked. */
class FakePhone : PushPhone {
    override var obstacle: PushObstacle? = null
    override var allowed = true
    var listening: Boolean? = null
    var cleared = 0
    var tokens = 0
    var deleted = 0
    var offline = false
    var beforeToken: () -> Unit = {}
    override fun token(): String { check(!offline); beforeToken(); return "fictional-token-${++tokens}" }
    override fun deleteToken() { check(!offline); deleted++ }
    override fun listen(on: Boolean) { listening = on }
    override fun clearShown() { cleared++ }
    /** How often Google's service was contacted. */
    val contacts get() = tokens + deleted
}

class PushInstallationTest {
    private val server = ProfileServer()
    private val api = NotificationsApi(server.api)
    private val file = MemoryBytes()
    private val phone = FakePhone()
    private var push = PushInstallation(file, phone).apply { start() }

    private val registered = fixture("notification-installation-registered")
    private fun preferences(push: Boolean) = fixture("account-preferences-en").apply {
        getJSONObject("preferences").getJSONObject("notifications").put("push", push)
    }
    /** Turns it on for [did] and returns the installation ID the server got. */
    private fun turnOn(did: String = ALICE): String {
        server.answer(preferences(true)); server.answer(registered)
        push.turnOn(did, api)
        server.sent()
        return server.sent().body!!.getString("installationId")
    }
    private fun restart() { push.settle(); push = PushInstallation(file, phone).apply { start(); settle() } }
    private fun failure(block: () -> Unit) = assertThrows(MemberFailure::class.java) { block() }.code

    @After fun stop() = server.stop()

    @Test fun nothingContactsGoogleBeforeTheMemberTurnsItOn() {
        push.keepOnly(ALICE); push.register(ALICE, api); push.signOut(ALICE, api); push.ended(); push.forget()
        restart()
        assertEquals(0, phone.contacts)
        assertEquals(0, server.requests)
        assertEquals(false, phone.listening)
        assertNull(file.content)
        assertFalse(push.arrived())
    }

    @Test fun turningOnAsksForPushFirstAndRegistersARandomInstallation() {
        server.answer(preferences(false)); server.answer(preferences(true)); server.answer(registered)
        push.turnOn(ALICE, api)
        assertEquals("GET /api/account/preferences", server.sent().line)
        val choice = server.sent()
        assertEquals("PUT /api/account/preferences", choice.line)
        assertTrue(choice.body!!.getJSONObject("preferences").getJSONObject("notifications").getBoolean("push"))
        val sent = server.sent()
        assertEquals("POST /api/notifications/installations", sent.line)
        assertEquals(fixture("notification-installation-fcm").keys().asSequence().toSet(), sent.body!!.keys().asSequence().toSet())
        assertEquals("fcm", sent.body.getString("platform"))
        assertEquals("fictional-token-1", sent.body.getString("token"))
        val id = sent.body.getString("installationId")
        assertEquals(4, UUID.fromString(id).version())
        assertEquals(ALICE, push.owner)
        // The server's own words: registered, and nothing is sent yet.
        assertEquals(Registered(false), push.registered)
        assertTrue(push.arrived())
        restart()
        assertEquals(ALICE, push.recipient())
        assertEquals(true, phone.listening)
        server.answer(registered); push.register(ALICE, api)
        assertEquals("The same phone keeps its ID", id, server.sent().body!!.getString("installationId"))
    }

    @Test fun anyFailureWhileTurningOnLeavesItOff() {
        server.drop()
        assertEquals("OFFLINE", failure { push.turnOn(ALICE, api) })
        assertNull(push.owner); assertEquals(false, phone.listening); assertEquals(0, phone.contacts)
        phone.offline = true
        server.answer(preferences(true))
        assertEquals(PUSH_SERVICE_UNAVAILABLE, failure { push.turnOn(ALICE, api) })
        assertNull(push.owner)
        phone.offline = false
        server.answer(preferences(true)); server.refuse("INTERNAL_ERROR", 500)
        failure { push.turnOn(ALICE, api) }
        assertNull(push.owner); assertEquals(false, phone.listening)
        restart()
        assertTrue(phone.deleted > 0)
        assertNull(file.content)
        file.failing = true
        assertEquals(PUSH_SERVICE_UNAVAILABLE, failure { push.turnOn(ALICE, api) })
        assertEquals(false, phone.listening)
    }

    @Test fun signOutRemovesTheRegistrationWhileTheSessionWorks() {
        val id = turnOn()
        server.answer(fixture("notification-installation-removed"))
        push.signOut(ALICE, api)
        val removal = server.sent()
        assertEquals("DELETE /api/notifications/installations", removal.line)
        assertEquals(id, removal.body!!.getString("installationId"))
        push.forget(); push.settle()
        assertEquals(1, phone.deleted)
        assertEquals(1, phone.cleared)
        assertNull(push.recipient())
        assertNull(file.content)
        assertNotEquals("The next owner gets another ID", id, turnOn(BOB))
    }

    @Test fun offlineSignOutStopsAtOnceAndDeletesTheTokenAtTheNextStart() {
        turnOn()
        phone.offline = true
        server.drop()
        push.signOut(ALICE, api); push.forget()
        assertEquals(false, phone.listening)
        assertFalse(push.arrived())
        assertNull(push.owner)
        restart()
        assertEquals(0, phone.deleted)
        assertEquals(false, phone.listening)
        // The record that is left names no account.
        assertFalse(String(file.content!!).contains(ALICE))
        phone.offline = false
        restart()
        assertEquals(1, phone.deleted)
        assertNull(file.content)
        restart()
        assertEquals(1, phone.deleted)
    }

    @Test fun signOutWorksWhenThePhoneCannotSave() {
        turnOn()
        file.failing = true
        push.forget()
        assertNull(push.owner); assertEquals(false, phone.listening); assertNull(file.content)
    }

    @Test fun anotherAccountEndsThePreviousOnesPush() {
        turnOn()
        push.keepOnly(BOB); push.settle()
        assertNull(push.owner); assertEquals(false, phone.listening); assertEquals(1, phone.deleted)
        push.register(BOB, api)
        assertEquals("Only a choice of their own registers it", 2, server.requests)
        push.keepOnly(BOB)
        assertEquals(1, phone.deleted)
    }

    @Test fun aRefusedSessionStopsPushUntilTheSameMemberIsBack() {
        val id = turnOn()
        push.ended(); push.settle()
        assertEquals(false, phone.listening); assertFalse(push.arrived()); assertEquals(1, phone.deleted)
        restart()
        assertEquals(ALICE, push.owner)
        assertEquals("Not before the member is back", false, phone.listening as Any?)
        push.keepOnly(ALICE)
        assertEquals(true, phone.listening)
        server.answer(registered); push.register(ALICE, api)
        val again = server.sent().body!!
        assertEquals(id, again.getString("installationId"))
        assertEquals("fictional-token-2", again.getString("token"))
        // A refusal the phone could not act on offline is finished before a new token is made.
        phone.offline = true
        push.ended(); push.settle()
        assertFalse(push.listening)
        phone.offline = false
        push.keepOnly(ALICE)
        server.answer(registered); push.register(ALICE, api)
        assertEquals(2, phone.deleted)
        assertTrue(push.listening)
    }

    @Test fun aTokenHeldByAnotherAccountIsReplacedOnce() {
        turnOn()
        server.answer(fixture("notification-installation-conflict"), 409); server.answer(registered)
        push.register(ALICE, api)
        assertEquals("fictional-token-2", server.sent().body!!.getString("token"))
        assertEquals("fictional-token-3", server.sent().body!!.getString("token"))
        assertEquals(1, phone.deleted)
        repeat(2) { server.answer(fixture("notification-installation-conflict"), 409) }
        assertEquals("INSTALLATION_OWNERSHIP_CONFLICT", failure { push.register(ALICE, api) })
        assertEquals(ALICE, push.owner)
    }

    @Test fun pushTurnedOffForTheAccountElsewhereTurnsThisPhoneOff() {
        turnOn()
        server.refuse("PUSH_OPT_IN_REQUIRED", 409)
        assertEquals("PUSH_OPT_IN_REQUIRED", failure { push.register(ALICE, api) })
        push.settle()
        assertNull(push.owner); assertEquals(false, phone.listening); assertEquals(1, phone.deleted)
    }

    @Test fun signingOutWhileTheTokenIsMadeRegistersNobody() {
        phone.beforeToken = { push.forget() }
        server.answer(preferences(true))
        push.turnOn(ALICE, api); push.settle()
        assertNull(push.owner)
        assertEquals("Only the preferences were read", 1, server.requests)
        assertEquals(1, phone.deleted)
    }

    @Test fun aNewTokenAsksTheOpenAppToRegisterAgain() {
        turnOn()
        val before = push.renewals
        push.renewed()
        assertEquals(before + 1, push.renewals)
        server.answer(registered); push.register(ALICE, api)
        assertEquals("fictional-token-2", server.sent().body!!.getString("token"))
    }

    @Test fun aRecordThatCannotBeReadHasNoOwner() {
        file.content = "{\"id\":".toByteArray()
        restart()
        assertNull(push.owner); assertEquals(false, phone.listening); assertEquals(1, phone.deleted); assertNull(file.content)
    }

    private fun assertEquals(expected: Boolean, actual: Boolean?) = org.junit.Assert.assertEquals(expected as Any, actual)

    private companion object {
        const val ALICE = "did:plc:fictional-alice"
        const val BOB = "did:plc:fictional-bob"
    }
}
