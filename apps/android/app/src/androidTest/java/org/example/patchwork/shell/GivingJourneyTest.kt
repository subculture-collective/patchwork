package org.example.patchwork.shell

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.giving.giftsScreen
import org.example.patchwork.shell.giving.givingEnabled
import org.example.patchwork.shell.home.HomePanel
import org.example.patchwork.shell.home.HomeViewModel
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class GivingJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() }

    @Volatile private var tiers: String? = "support-tiers"
    @Volatile private var account: String? = null
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val name = when (request.requestUrl!!.encodedPath) {
                    "/api/support/tiers" -> tiers
                    "/api/account/support" -> account
                    else -> null
                }
                return if (name == null) MockResponse().setResponseCode(500).setBody("{}")
                    else MockResponse().setBody(if (name.startsWith("{")) name else fixture(name))
            }
        }
        start()
    }
    // Made here: looking the address up on the main thread is refused.
    private val base = server.url("/api").newBuilder().host("127.0.0.1").build().toString()

    @After fun stop() = server.shutdown()

    private fun requests() = generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }
        .map { "${it.method} ${it.path}" }.toList()
    private fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
    private fun shows(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String) = compose.waitUntil(20_000) { shows(tag) }
    private fun text(value: String) = compose.onNodeWithText(value, substring = true).performScrollTo()

    @Test fun homeLinksToTheWebPageUnlessTheServerSaysGivingIsOff() {
        val public = PublicApi(base)
        val model = HomeViewModel({ error("This journey reads no listings") }, { true }, MainScope(), Dispatchers.IO) {
            givingEnabled(public)
        }
        val acted = mutableListOf<ListingAction>()
        var works = true
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    HomePanel(model.state, {}, {}, {}, { acted.add(it); works }, model.givingOff)
                }
            }
        }
        // Nobody is signed in here: the entry is the same for everyone.
        text("Support Patchwork").assertIsDisplayed()
        text("Your gift pays for running Patchwork").assertIsDisplayed()
        text("change what you can do on Patchwork").assertIsDisplayed()
        text("not a registered charity").assertIsDisplayed()
        tap("home.give")
        assertEquals(listOf(ListingAction.Open(BuildConfig.WEB_ORIGIN + "/support")), acted)

        tiers = "support-tiers-off"
        compose.runOnUiThread { model.refresh() }
        waitFor("home.give.off")
        compose.onNodeWithTag("home.give").assertDoesNotExist()
        text("not available right now").assertIsDisplayed()
        text("not a registered charity").assertIsDisplayed()

        // It cannot be checked, so the link is back.
        tiers = null
        compose.runOnUiThread { model.refresh() }
        waitFor("home.give")
        compose.onNodeWithTag("home.give.off").assertDoesNotExist()

        works = false
        tap("home.give")
        compose.onNodeWithTag("home.give.unopened").performScrollTo().assertTextContains("/support", substring = true)
    }

    /** The member's screen as the app shows it, with the pages it asks the phone to open. */
    private fun show(member: Member, opened: MutableList<Intent>) {
        compose.setContent {
            val context = LocalContext.current
            val recording = remember(context) {
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) { opened.add(intent) }
                }
            }
            CompositionLocalProvider(LocalContext provides (recording as Context), LocalViewModelStoreOwner provides member) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { giftsScreen.content(member) }
                }
            }
        }
    }

    private fun member() = Member("did:plc:fictionalgiver", MemberApi(base, { "s".repeat(43) }, {}))

    @Test fun aMemberSeesTheirGiftsAndManagesThemOnTheWebsite() {
        val opened = mutableListOf<Intent>()
        val member = member()
        show(member, opened)
        // The first read fails.
        waitFor("gifts.error")
        text("could not be loaded").assertIsDisplayed()
        account = "account-support"
        tap("gifts.retry")
        waitFor("gifts.manage")

        fun all(tag: String) = compose.onAllNodesWithTag(tag)
        all("gifts.monthly").assertCountEquals(3)
        all("gifts.gift").assertCountEquals(3)
        for ((index, words) in listOf(
            listOf("$3.00 a month", "Patchwork general fund", "Active", "Renews "),
            listOf("$10.00 a month", "Fictional Tool Library", "Active", "Ends "),
            listOf("$3.00 a month", "Fictional Tool Library", "Cancelled"),
        ).withIndex()) {
            val row = all("gifts.monthly")[index].performScrollTo()
            words.forEach { row.assertTextContains(it, substring = true) }
        }
        for ((index, words) in listOf(
            listOf("$25.00", "Patchwork general fund", "2026", "Received"),
            listOf("$10.50", "Fictional Tool Library", "Refunded"),
            listOf("$5.00", "Pending"),
        ).withIndex()) {
            val row = all("gifts.gift")[index].performScrollTo()
            words.forEach { row.assertTextContains(it, substring = true) }
        }
        // No tier name, badge or recognition setting, though the answer carries them.
        for (absent in listOf("tier", "Neighbor", "badge", "supporter", "Recognition")) {
            compose.onAllNodesWithText(absent, substring = true, ignoreCase = true).assertCountEquals(0)
        }

        tap("gifts.manage")
        compose.runOnIdle {
            assertEquals(listOf(BuildConfig.WEB_ORIGIN + "/settings"), opened.map { it.dataString })
            // A browser opens it, not this app.
            assertTrue(opened[0].selector!!.hasCategory(Intent.CATEGORY_BROWSABLE))
        }
        // The app only ever reads. It starts no checkout or billing session.
        val asked = requests()
        assertTrue(asked.isNotEmpty() && asked.all { it == "GET /api/account/support" })

        compose.runOnUiThread { member.viewModelStore.clear() }
    }

    @Test fun nothingToManageAndUnknownStatusesAreShownForWhatTheyAre() {
        account = JSONObject(fixture("account-support")).apply {
            put("manageable", org.json.JSONArray())
            getJSONArray("donations").getJSONObject(0).put("status", "on_hold")
            getJSONArray("subscriptions").getJSONObject(0).put("status", "on_hold")
        }.toString()
        show(member(), mutableListOf())
        waitFor("gifts.gift")
        compose.onNodeWithTag("gifts.manage").assertDoesNotExist()
        val gift = compose.onAllNodesWithTag("gifts.gift")[0].performScrollTo()
        gift.assertTextContains("Unknown status", substring = true)
        val monthly = compose.onAllNodesWithTag("gifts.monthly")[0].performScrollTo()
        monthly.assertTextContains("Unknown status", substring = true)
        monthly.assert(!hasText("Renews", substring = true))
    }

    @Test fun aMemberWhoHasNotGivenIsToldSo() {
        account = "account-support-empty"
        show(member(), mutableListOf())
        waitFor("gifts.empty")
        compose.onNodeWithTag("gifts.manage").assertDoesNotExist()
        compose.onNodeWithTag("gifts.gift").assertDoesNotExist()
    }
}
