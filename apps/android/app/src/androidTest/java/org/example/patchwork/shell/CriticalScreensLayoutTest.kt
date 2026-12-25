package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.lang.reflect.Proxy
import java.time.Instant
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.chat.*
// The shell has a Message too.
import org.example.patchwork.shell.chat.Message
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.giving.Gift
import org.example.patchwork.shell.giving.GiftHistory
import org.example.patchwork.shell.giving.GiftsPanel
import org.example.patchwork.shell.giving.GiftsState
import org.example.patchwork.shell.giving.MonthlyGift
import org.example.patchwork.shell.home.*
import org.example.patchwork.shell.inbox.*
import org.example.patchwork.shell.listing.*
import org.example.patchwork.shell.location.*
import org.example.patchwork.shell.notifications.*
import org.example.patchwork.shell.posting.*
import org.example.patchwork.shell.safety.*
import org.example.patchwork.shell.safety.Service
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * The screens that matter most, at 320 dp and 200% text, in the lengthened (en-XA) and the right-to-left (ar-XB)
 * pseudolanguage. The journeys of each feature do the same in Spanish. Nothing here reaches a server.
 */
class CriticalScreensLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:fictionalowner"
    private val other = "did:plc:fictionalhelper"
    private val post = "at://$me/app.patchwork.aid.post/groceries"
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val time = "2026-12-01T12:00:00.000Z"

    /** Actions that do nothing. [values] are the properties a screen reads from them. */
    private inline fun <reified T> nothing(values: Map<String, Any> = emptyMap()): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, arguments ->
            when (method.name) {
                "equals" -> self === arguments[0]
                "hashCode" -> 0
                "toString" -> T::class.java.simpleName
                else -> values[method.name]
            }
        } as T

    /** Shows [screen] in both languages. Every control in [tags] must be reachable, and no text cut off. */
    private fun check(vararg tags: String, screen: @Composable () -> Unit) {
        val base = instrumentation.targetContext
        val contexts = listOf("en-XA", "ar-XB").associateWith { tag ->
            base.createConfigurationContext(Configuration(base.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(tag))
                fontScale = 2f
            })
        }
        contexts.values.forEach { assertNotEquals("Browse", it.getString(R.string.shell_browse)) }
        var language by mutableStateOf("en-XA")
        compose.setContent {
            val context = contexts.getValue(language)
            CompositionLocalProvider(
                LocalContext provides context, LocalConfiguration provides context.resources.configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
                LocalLayoutDirection provides if (language == "ar-XB") LayoutDirection.Rtl else LayoutDirection.Ltr,
                // The translated context hides the activity that asks for permissions.
                LocalActivityResultRegistryOwner provides compose.activity,
                LocalSafety provides nothing<SafetyActions>(mapOf("getDid" to me, "getState" to SafetyState())),
            ) {
                MaterialTheme {
                    key(language) {
                        Box(Modifier.width(320.dp).fillMaxHeight()) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { screen() }
                        }
                    }
                }
            }
        }
        for (tag in contexts.keys) {
            compose.runOnIdle { language = tag }
            for (name in tags) {
                val control = compose.onNodeWithTag(name).performScrollTo()
                assertTrue("$tag: $name is not displayed", control.isDisplayed())
                val bounds = control.getUnclippedBoundsInRoot()
                assertTrue("$tag: $name leaves the screen", bounds.left >= 0.dp && bounds.right <= 320.dp)
            }
            // What a person types scrolls in its field, so only the app's own text counts.
            val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and
                SemanticsMatcher.keyNotDefined(SemanticsActions.SetText), useUnmergedTree = true).fetchSemanticsNodes()
            compose.runOnUiThread {
                for (node in texts) {
                    val results = mutableListOf<TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                    results.forEach { assertFalse("$tag: cut off: ${it.layoutInput.text}", it.didOverflowHeight) }
                }
            }
        }
    }

    private val place = PublicCard("at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen",
        "Fictional Community Kitchen", "", "sourced-public", category = "food-bank", phone = "+1-202-555-0100",
        sourceName = "Fictional source", retrievedAt = "2026-11-10T00:00:00.000Z")
    private val request = PublicCard(post, "Fictional groceries", "A fictional example.", "synthetic", status = "open", postType = "request")

    @Test fun homeWithItsHelpLines() = check("crisis.911", "crisis.988", "crisis.211", "home.ask", "home.nearby", "home.zip",
        "home.find", "home.count", "home.directory", "home.map", "home.needs", "home.offer", "home.service", "home.terms",
        "home.privacy", "home.guidelines", "home.support", "home.give") {
        HomePanel(HomeState(listings = NearbyListings(listOf(place), 1, listOf(request), now, stale = true)), {}, {}, {}, { true })
    }

    @Test fun yourGifts() = check("gifts.gift", "gifts.manage") {
        val history = GiftHistory(listOf(Gift("Fictional Tool Library", 1_000_000, "incomplete_expired", time)),
            listOf(MonthlyGift("Patchwork general fund", 1_000_000, "past_due", time, false)), true)
        GiftsPanel(GiftsState(history), {}, "https://web.example.test/settings") { true }
    }

    @Test fun browse() = check("discovery.search", "discovery.zip", "discovery.apply", "discovery.stale", "discovery.card",
        "discovery.next") {
        DiscoveryPanel(DiscoveryState(result = DiscoveryResult(PublicPage(listOf(request), 1, 21, true, now), true)), {}, {}, {}, {})
    }

    @Test fun aListing() {
        val body = instrumentation.context.assets.open("listing-detail.json").bufferedReader().use { it.readText() }
        val listing = ListingDecoder.decode(JSONObject(body), place.id, now)
        check("listing.address", "listing.confirmed", "listing.website", "listing.call", "listing.directions", "listing.share",
            "listing.print", "listing.ask", "listing.source") {
            ListingPanel(ListingState(ListingTarget(place.id, "all", place), listing), "https://web.example.test", {}, { true }, {})
        }
    }

    @Test fun signIn() = check("auth.message", "auth.handle", "auth.start") {
        AuthPanel(AuthState(code = "NATIVE_AUTH_UNAVAILABLE"), false, {}, {}, { _, _ -> }, {}, {})
    }

    @Test fun consent() {
        val documents = listOf("terms-of-use", "privacy-notice", "community-guidelines", "synthetic-data-disclosure",
            "location-sharing-consent")
        check("consent.effect", *documents.map { "consent.$it" }.toTypedArray(), "consent.adult", "auth.accept",
            "auth.refresh", "auth.logout") {
            AuthPanel(AuthState(AuthPhase.CONSENT, me, PolicyStatus("2026-12-fictional", documents, true)), false, {}, {},
                { _, _ -> }, {}, {})
        }
    }

    @Test fun writingAPost() = check("posting.keepDraft", "posting.replaceDraft", "posting.request", "posting.offer", "posting.zip",
        "posting.field.title", "posting.field.description", "posting.category", "posting.urgency", "posting.tags", "posting.start",
        "posting.start.clear", "posting.end", "posting.check", "posting.publish", "posting.delete") {
        PostingPanel(PostingState(PostingDraft(title = "Fictional soup", startAt = "2026-12-24T09:00"), restored = true,
            saveFailed = true, offered = PostingDraft(title = "Another fictional request")), {}, {}, {}, {}, {}) { _, _ -> }
    }

    private val connection = Connection("connection-1", "offer-1", post, "request", "active", other, true, time, null)
    private val inbox = Inbox(listOf(Entry("entry-1", "offer", "New offer", "A fictional summary", "/inbox?uri=$post", post, null,
        time, true)), 1, Connections(listOf(connection), emptyMap()))

    @Test fun theInbox() = check("inbox.refresh", "inbox.offers", "inbox.posts", "inbox.connection", "inbox.unreadOnly",
        "inbox.open", "inbox.read") { InboxPanel(InboxState(data = inbox), nothing()) {} }

    @Test fun oneConnection() = check("inbox.back", "inbox.refresh", "inbox.post", "inbox.complete", "inbox.cancel") {
        InboxPanel(InboxState(data = inbox, open = connection.id), nothing()) {}
    }

    @Test fun aChat() {
        val messages = listOf(Message("m1", 1, me, true, "A fictional note.", "read", time),
            Message("m2", 2, other, false, null, null, time))
        check("chat.back", "chat.title", "chat.refresh", "chat.trust", "chat.older", "chat.act", "chat.stale", "chat.paused",
            "chat.readable", "chat.text", "chat.unconfirmed", "chat.send") {
            ChatPanel(ChatState(ChatTarget.Conversation("conversation-1"),
                Conversation("conversation-1", ChatKind.DIRECT, "connection-1", other, other, 1),
                mapOf(other to "helper.example.test"), messages).copy(older = 1, stale = true, paused = true,
                outgoing = Outgoing("A fictional answer.", "key", unconfirmed = true)), nothing())
        }
    }

    @Test fun beforeSharingAnExactLocation() = check("location.back", "location.with", "location.start") {
        LocationPanel("@helper.example.test", LocationState(), nothing(), {}, {})
    }

    @Test fun whileSharingAnExactLocation() = check("location.stop", "location.status", "location.left", "location.own",
        "location.sent", "location.settings", "location.about", "location.share", "location.received", "location.old") {
        // In the open sea.
        LocationPanel("@helper.example.test", LocationState(Phase.CONFIRMED, 600, SharedLocation(12.3456789, -98.7654321, time), 90,
            OwnSharing(sent = Sent(time, 8, 40), trouble = Trouble.APPROXIMATE)), nothing(), {}, {})
    }

    @Test fun reportingAndBlocking() = check("restriction.check", "restriction.consent.open", "safety.report", "safety.block",
        "safety.list.unavailable", "safety.emergency", "safety.reason", "safety.details") {
        val restrictions = Restrictions(ServiceState(Service.PAUSED, "A fictional pause."), consent = true)
        RestrictionNotices(restrictions, {})
        RecordSafety("at://$other/app.patchwork.aid.post/groceries")
        SafetyPanel(restrictions)
        // A dialog takes the phone's own settings, so what it says is laid out here.
        ReportForm(Report(post, ReportReason.ABUSE, "Fictional details."), true, nothing())
        BlockEffects()
    }

    @Test fun notifications() = check("notifications.counts", "notifications.refresh", "notifications.readAll", "notification.open",
        "notification.mark", "notification.archive", "notifications.more") {
        NotificationsPanel(NotificationsState(items = listOf(MemberNotification("7d1f3c52-0000-4000-8000-000000000101", "New message",
            "Open Patchwork to read a new message.", false, false, "/chat?conversation=7d1f3c52-0000-4000-8000-000000000003", time)),
            unread = 1, total = 1, next = "7d1f3c52-0000-4000-8000-000000000101"), nothing())
    }

    @Test fun notificationChannels() = check("channels.refresh", "channels.phone", "channels.phone.off", "channels.phone.settings",
        "channels.email.address", "channels.email.state", "channels.email.code", "channels.email.confirm", "channels.email.remove") {
        ChannelsPanel(ChannelsState(Channels(true, false, "member@example.org", false), PhoneStatus.HELD_BACK,
            failure = R.string.member_offline), nothing(), {}, {})
    }
}
