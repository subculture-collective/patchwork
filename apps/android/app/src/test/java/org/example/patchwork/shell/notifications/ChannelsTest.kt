package org.example.patchwork.shell.notifications

import kotlinx.coroutines.Dispatchers
import org.example.patchwork.shell.R
import org.example.patchwork.shell.posting.MemoryBytes
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class ChannelsTest {
    private val server = ProfileServer()
    private val phone = FakePhone()
    private val push = PushInstallation(MemoryBytes(), phone).apply { start() }
    private val model = ChannelsViewModel(NotificationsApi(server.api), DID, push, server.scope(), Dispatchers.Unconfined)
    private val none = fixture("notification-channels").getJSONObject("none")
    private val active = fixture("notification-channels").getJSONObject("active")
    private val email = fixture("notification-email")
    private val refusals = fixture("notification-refusals")

    private fun preferences(channel: String, on: Boolean) = fixture("account-preferences-en").apply {
        getJSONObject("preferences").getJSONObject("notifications").put(channel, on)
    }
    private fun load(channels: JSONObject = none) { server.answer(channels); model.reload(); server.sent() }
    private fun turnOn(deliveryAvailable: Boolean = false) {
        server.answer(preferences("push", true))
        server.answer(fixture("notification-installation-registered").put("deliveryAvailable", deliveryAvailable))
        server.answer(active)
        assertTrue(model.turnOn())
        repeat(3) { server.sent() }
    }

    @After fun stop() = server.stop()

    @Test fun anAddressIsAddedConfirmedAndRemoved() {
        load()
        assertNull(model.state.channels!!.address)
        model.editEmail(" member@example.org ")
        server.answer(email.getJSONObject("requested"))
        server.answer(preferences("email", false)); server.answer(preferences("email", true))
        server.answer(JSONObject(active.toString()).apply { getJSONObject("email").put("verified", false) })
        model.addEmail()
        val add = server.sent()
        assertEquals("POST /api/notifications/email", add.line)
        assertEquals("member@example.org", add.body!!.getString("email"))
        server.sent()
        assertTrue(server.sent().body!!.getJSONObject("preferences").getJSONObject("notifications").getBoolean("email"))
        server.sent()
        assertEquals(R.string.notifications_email_sent, model.state.emailNotice)
        assertEquals("", model.state.email)
        assertFalse(model.state.channels!!.verified)
        // The link from the email, pasted as it is.
        model.editCode("https://patchwork.example.test/notifications?emailToken=$CODE")
        assertFalse(model.state.toString().contains(CODE))
        server.answer(email.getJSONObject("confirmed")); server.answer(preferences("email", true)); server.answer(active)
        model.confirmEmail()
        val confirm = server.sent()
        assertEquals("POST /api/notifications/email/confirm", confirm.line)
        assertEquals(CODE, confirm.body!!.getString("token"))
        assertTrue(model.state.channels!!.verified)
        repeat(2) { server.sent() }
        server.answer(email.getJSONObject("disabled")); server.answer(preferences("email", false)); server.answer(none)
        model.removeEmail()
        assertEquals("DELETE /api/notifications/email", server.sent().line)
        assertNull(model.state.channels!!.address)
        assertEquals(R.string.notifications_email_removed, model.state.emailNotice)
    }

    @Test fun everyRefusalOfAnAddressHasItsOwnSentence() {
        load()
        val sentences = mapOf("invalidEmail" to R.string.notifications_email_invalid, "emailTaken" to R.string.notifications_email_taken,
            "emailUnavailable" to R.string.notifications_email_unavailable, "emailNotSent" to R.string.notifications_email_not_sent)
        for ((name, sentence) in sentences) {
            val refusal = refusals.getJSONObject(name)
            model.editEmail("member@example.org")
            server.refuse(refusal.getString("code"), refusal.getInt("status")); server.answer(none)
            model.addEmail()
            assertEquals(name, sentence, model.state.emailNotice)
            assertEquals("What was typed stays", "member@example.org", model.state.email)
        }
        val before = server.requests
        for (code in listOf("short", "https://patchwork.example.test/notifications", "https://patchwork.example.test/?emailToken=x")) {
            model.editCode(code); model.confirmEmail()
            assertEquals(R.string.notifications_code_invalid, model.state.emailNotice)
        }
        assertEquals(before, server.requests)
    }

    @Test fun aRegisteredPhoneIsNoPromiseThatAnythingArrives() {
        load()
        assertEquals(PhoneStatus.OFF, model.state.phone)
        turnOn(deliveryAvailable = false)
        assertEquals(PhoneStatus.NOT_SENT, model.state.phone)
        server.answer(fixture("notification-installation-registered").put("deliveryAvailable", true)); server.answer(active)
        model.retry()
        assertEquals(PhoneStatus.ON, model.state.phone)
        // Turned off later in the phone's settings.
        phone.allowed = false; model.look()
        assertEquals(PhoneStatus.HELD_BACK, model.state.phone)
        phone.allowed = true; model.look()
        assertEquals(PhoneStatus.ON, model.state.phone)
        repeat(2) { server.sent() }
        server.drop(); server.answer(active); model.turnOff()
        assertEquals("DELETE /api/notifications/installations", server.sent().line)
        assertEquals(PhoneStatus.OFF, model.state.phone)
        assertEquals(R.string.notifications_phone_stopped, model.state.phoneNotice)
    }

    @Test fun nothingIsSentUntilThePhoneAllowsNotifications() {
        phone.allowed = false
        load()
        assertFalse(model.turnOn())
        model.answered(granted = false, canAskAgain = true)
        assertEquals(Permission.DENIED, model.state.refused)
        model.answered(granted = false, canAskAgain = false)
        assertEquals(Permission.BLOCKED, model.state.refused)
        assertEquals(0, phone.contacts); assertEquals(1, server.requests)
        // Allowed in the settings: the sentence goes, and the member still has to turn it on.
        phone.allowed = true; model.look()
        assertNull(model.state.refused)
        assertEquals(PhoneStatus.OFF, model.state.phone)
        server.answer(preferences("push", true)); server.answer(fixture("notification-installation-registered")); server.answer(active)
        model.answered(granted = true, canAskAgain = true)
        assertEquals(PhoneStatus.NOT_SENT, model.state.phone)
    }

    @Test fun aBuildOrPhoneWithoutTheServiceSaysSo() {
        for ((obstacle, status) in listOf(PushObstacle.NOT_IN_BUILD to PhoneStatus.NOT_IN_BUILD, PushObstacle.NO_SERVICES to PhoneStatus.NO_SERVICES)) {
            phone.obstacle = obstacle
            load()
            assertEquals(status, model.state.phone)
        }
        assertEquals(0, phone.contacts)
    }

    @Test fun aServiceThatDoesNotAnswerLeavesItOff() {
        load()
        phone.offline = true
        server.answer(preferences("push", true)); server.answer(none)
        model.turnOn()
        assertEquals(PhoneStatus.OFF, model.state.phone)
        assertEquals(R.string.notifications_phone_service, model.state.phoneNotice)
    }

    private companion object {
        const val DID = "did:plc:fictional-member"
        val CODE = "e".repeat(43)
    }
}
