package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.notifications.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Both panels at the width and text size where they are hardest to use. Nothing here reaches a server or Google. */
class NotificationsJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val done = mutableListOf<String>()

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        MaterialTheme {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { content() }
            }
        }
    }
    private fun tag(name: String) = compose.onNodeWithTag(name)
    private fun press(name: String) = tag(name).performScrollTo().assertIsEnabled().performClick()

    @Test fun theListIsReadFilteredAndOpened() {
        val chat = MemberNotification("7d1f3c52-0000-4000-8000-000000000101", "New message", "Open Patchwork to read a new message.",
            false, false, "/chat?conversation=7d1f3c52-0000-4000-8000-000000000003", "2026-12-20T15:00:00.000Z")
        val old = chat.copy(id = "7d1f3c52-0000-4000-8000-000000000104", title = "Patchwork notice", read = true, archived = true, path = null)
        var state by mutableStateOf(NotificationsState(busy = true))
        show {
            NotificationsPanel(state, object : NotificationsActions {
                override fun reload() { done += "reload" }
                override fun filter(filter: NotificationFilter) { done += "filter ${filter.wire}" }
                override fun more() { done += "more" }
                override fun mark(item: MemberNotification, read: Boolean) { done += "mark $read" }
                override fun markAllRead() { done += "all" }
                override fun archive(item: MemberNotification) { done += "archive" }
                override fun open(item: MemberNotification) { done += "open" }
            }) { done += "website $it" }
        }
        tag("notifications.loading").assertExists()
        tag("notifications.none").assertDoesNotExist()
        compose.runOnIdle { state = NotificationsState(items = listOf(chat, old), unread = 1, total = 1, next = old.id) }
        tag("notifications.counts").assertTextEquals("1 unread · 1 active")
        for (name in listOf("notification.open", "notification.mark", "notification.archive", "notifications.readAll", "notifications.more"))
            press(name)
        assertEquals(listOf("open", "mark true", "archive", "all", "more"), done)
        compose.runOnIdle { state = NotificationsState(items = emptyList(), unread = 0, notice = R.string.notifications_on_website, website = "/settings") }
        tag("notifications.none").assertExists()
        tag("notifications.readAll").assertDoesNotExist()
        press("notifications.website")
        assertEquals("website /settings", done.last())
        compose.runOnIdle { state = NotificationsState(failure = R.string.member_offline) }
        tag("notifications.none").assertDoesNotExist()
        press("notifications.refresh")
    }

    @Test fun thisPhoneSaysWhatItCanDoAndOffersOnlyThat() {
        var state by mutableStateOf(ChannelsState(Channels(false, false, null, false), PhoneStatus.NOT_IN_BUILD))
        show {
            ChannelsPanel(state, object : ChannelsActions {
                override fun reload() { done += "reload" }
                override fun editEmail(value: String) { state = state.copy(email = value) }
                override fun editCode(value: String) { state = state.copy(code = value) }
                override fun addEmail() { done += "add" }
                override fun confirmEmail() { done += "confirm" }
                override fun removeEmail() { done += "remove" }
                override fun turnOn() = true
                override fun answered(granted: Boolean, canAskAgain: Boolean) {}
                override fun turnOff() { done += "off" }
                override fun retry() { done += "retry" }
            }, turnOn = { done += "on" }, openSettings = { done += "settings" })
        }
        val buttons = listOf("on", "off", "settings", "retry")
        val offered = mapOf(PhoneStatus.NOT_IN_BUILD to emptySet(), PhoneStatus.NO_SERVICES to emptySet(), PhoneStatus.OFF to setOf("on"),
            PhoneStatus.ON to setOf("off"), PhoneStatus.NOT_SENT to setOf("off"), PhoneStatus.UNCONFIRMED to setOf("off", "retry"),
            PhoneStatus.HELD_BACK to setOf("off", "settings"))
        for ((status, expected) in offered) {
            compose.runOnIdle { state = state.copy(phone = status); done.clear() }
            buttons.forEach { if (it in expected) press("channels.phone.$it") else tag("channels.phone.$it").assertDoesNotExist() }
            assertEquals(expected, done.toSet())
        }
        // Denied for good: the phone's settings are the only way.
        compose.runOnIdle { state = state.copy(phone = PhoneStatus.OFF, refused = Permission.BLOCKED) }
        press("channels.phone.settings")

        tag("channels.email.add").performScrollTo().assertIsNotEnabled()
        tag("channels.email.field").performScrollTo().performTextInput("member@example.org")
        press("channels.email.add")
        compose.runOnIdle { state = state.copy(channels = Channels(true, false, "member@example.org", false)) }
        tag("channels.email.code").performScrollTo().performTextInput("fictional")
        press("channels.email.confirm")
        compose.runOnIdle { state = state.copy(channels = Channels(true, false, "member@example.org", true)) }
        tag("channels.email.code").assertDoesNotExist()
        press("channels.email.remove")
        assertEquals(listOf("add", "confirm", "remove"), done.takeLast(3))
    }
}
