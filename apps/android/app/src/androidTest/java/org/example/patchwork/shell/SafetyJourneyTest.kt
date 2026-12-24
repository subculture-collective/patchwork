package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.inbox.inboxScreen
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.safety.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Reports, blocks and restricted states: the real screens and requests, answered from the shared wire fixtures. */
class SafetyJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:plc:fictionalowner"
    private val other = "did:plc:fictionalhelper"
    private val post = "at://$other/app.patchwork.aid.post/groceries"
    private val words = "Fictional private details."

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())
    private fun lost() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun refusal(name: String) = fixture("safety-refusals").getJSONObject(name)
        .let { json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status")) }

    @Volatile private var blocked = false
    @Volatile private var loseBlock = false
    @Volatile private var refuseReport = false
    private val changes = CopyOnWriteArrayList<Pair<String?, String>>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                if (path == "/api/reports" || path == "/api/blocks")
                    changes += request.getHeader("Idempotency-Key") to request.body.readUtf8()
                return when {
                    path == "/api/reports" -> if (refuseReport) refusal("reportSubject")
                        else json(fixture("safety-answers").getJSONObject("reported"), 201)
                    path == "/api/blocks" -> {
                        blocked = true
                        if (loseBlock) lost() else json(fixture("safety-answers").getJSONObject("blocked"), 201)
                    }
                    // What the server leaves out once one of the two has blocked the other.
                    path == "/api/coordination/mine" -> json(fixture("inbox-mine").apply {
                        if (blocked) keys().asSequence().toList().forEach { if (opt(it) is JSONArray) put(it, JSONArray()) }
                    })
                    path.startsWith("/api/inbox") -> json(fixture("inbox").apply {
                        if (blocked) put("items", JSONArray()).put("unread", 0)
                    })
                    path == "/api/outcomes/mine" -> json(JSONObject().put("feedback", JSONArray()))
                    path.startsWith("/api/identity/handles") -> json(JSONObject().put("handles",
                        JSONObject().put(other, "helper.example.test")))
                    path.startsWith("/api/query/aid-post") -> json(fixture("coordination-post"))
                    else -> lost()
                }
            }
        }
        start()
    }
    private val session = object : AccountSession {
        override fun startOver() { startOverNow() }
    }
    private var member: Member by mutableStateOf(Member(me, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}), session))
    private fun startOverNow() { member = member.renewed() }
    private var restrictions by mutableStateOf(Restrictions())
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val card = PublicCard(post, "Fictional groceries", "A fictional public summary", "demo", "open", "food")

    @After fun stop() {
        compose.runOnUiThread { member.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(matcher: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitMessage(tag: String, @StringRes id: Int) = await(hasTestTag(tag) and hasText(text(id)))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    /** A dialog's own buttons and a menu's choices do not scroll. */
    private fun press(tag: String) = node(tag).performClick()

    @Composable private fun App(signedIn: Boolean = true, content: @Composable () -> Unit) =
        CompositionLocalProvider(LocalSafety provides if (signedIn) safety(member) else null,
            LocalRestrictions provides restrictions) {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { content() }
                SafetyHost()
            }
        }

    @Composable private fun Post() = DiscoveryPanel(DiscoveryState(selected = card, detailFresh = true,
        result = DiscoveryResult(PublicPage(listOf(card), 1, 1, false, now), false),
        query = DiscoveryQuery(kind = DiscoveryKind.entries.first { it.isPosts })), {}, {}, {}, {})

    @Composable private fun InboxArea() {
        var open by remember { mutableStateOf<MemberScreen?>(inboxScreen) }
        MemberArea(member, true, listOf(inboxScreen), open, { open = it }) {}
    }

    private fun writeReport() {
        click("safety.report")
        node("safety.report.confirm").assertIsNotEnabled()
        node("safety.emergency").assertExists()
        click("safety.reason")
        press("safety.reason.ABUSE")
        node("safety.details").performScrollTo().performTextInput(words)
        press("safety.report.confirm")
    }

    @Test fun aPostIsReportedAndTheWordsAreGoneAfterwards() {
        compose.setContent { App { Post() } }
        writeReport()
        awaitMessage("safety.report.message", R.string.safety_reported)
        node("safety.details").assertDoesNotExist()
        compose.onNodeWithText(words).assertDoesNotExist()
        val sent = JSONObject(changes.single().second)
        assertEquals(post, sent.getString("subjectUri"))
        assertEquals("abuse", sent.getString("reason"))
        assertEquals(words, sent.getString("details"))
        press("safety.report.close")
        node("safety.report.message").assertDoesNotExist()
        node("safety.report").assertExists()
        click("safety.report")
        node("safety.details").assert(hasText(words).not())
    }

    @Test fun aRefusedReportIsNotCalledSentAndKeepsTheWords() {
        refuseReport = true
        compose.setContent { App { Post() } }
        writeReport()
        awaitMessage("safety.report.message", R.string.safety_report_refused)
        node("safety.details").assert(hasText(words))
        compose.onNodeWithText(text(R.string.safety_reported)).assertDoesNotExist()
        press("safety.report.close")
        compose.onNodeWithText(words).assertDoesNotExist()
    }

    @Test fun someoneSignedOutIsAskedToSignInAndNobodyReportsThemselves() {
        var signedIn by mutableStateOf(false)
        compose.setContent { App(signedIn) { RecordSafety(if (signedIn) "at://$me/app.patchwork.aid.post/mine" else post) } }
        node("safety.signIn").assertExists()
        node("safety.report").assertDoesNotExist()
        compose.runOnIdle { signedIn = true }
        node("safety.signIn").assertDoesNotExist()
        node("safety.report").assertDoesNotExist()
        node("safety.block").assertDoesNotExist()
    }

    private fun openArrangement() {
        await(hasTestTag("inbox.connection"))
        click("inbox.connection")
        await(hasText("Groceries needed"))
        // Named in the arrangement and on the button that blocks them.
        await(hasTestTag("safety.block") and hasText("@helper.example.test", substring = true))
    }

    private fun assertPrivateScreenIsGone() {
        await(hasTestTag("inbox.connections.none"))
        compose.onNodeWithText("Groceries needed").assertDoesNotExist()
        node("inbox.connection").assertDoesNotExist()
        node("inbox.complete").assertDoesNotExist()
    }

    @Test fun aBlockIsConfirmedAndClearsThePrivateScreen() {
        compose.setContent { App { InboxArea() } }
        openArrangement()
        click("safety.block")
        compose.onNodeWithText(text(R.string.safety_block_lasting)).assertExists()
        press("safety.block.close")
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        compose.onNodeWithText("Groceries needed").assertExists()

        click("safety.block")
        val before = member
        press("safety.block.confirm")
        awaitMessage("safety.block.message", R.string.safety_blocked)
        assertEquals(other, JSONObject(changes.single().second).getString("subjectDid"))
        compose.runOnIdle {
            assertNotSame(before, member)
            assertTrue(before.viewModelStore.keys().isEmpty())
        }
        press("safety.block.close")
        assertPrivateScreenIsGone()
    }

    @Test fun aLostAnswerClearsThePrivateScreenAndTheRetryIsTheSameBlock() {
        loseBlock = true
        compose.setContent { App { InboxArea() } }
        openArrangement()
        click("safety.block")
        press("safety.block.confirm")
        awaitMessage("safety.block.message", R.string.safety_block_unconfirmed)
        assertPrivateScreenIsGone()
        loseBlock = false
        press("safety.block.confirm")
        awaitMessage("safety.block.message", R.string.safety_blocked)
        assertEquals(1, changes.toSet().size)
        assertEquals(2, changes.size)
    }

    @Test fun theAppSaysThatItCannotListOrUndoBlocks() {
        compose.setContent { App { SafetyPanel(restrictions) } }
        node("safety.list.unavailable").performScrollTo().assertIsDisplayed()
        node("service.state").assertTextEquals(text(R.string.safety_service_unchecked))
    }

    @Test fun aPauseIsShownAndPostingIsClosedButReportingIsNot() {
        var checks = 0
        restrictions = Restrictions(ServiceState(Service.PAUSED, "A fictional pause."), check = { checks++ })
        compose.setContent { App {
            RestrictionNotices(restrictions, {})
            Post()
        } }
        node("service.state").assertTextEquals(text(R.string.safety_service_paused))
        compose.onNodeWithText("A fictional pause.").assertExists()
        compose.onNodeWithText(text(R.string.safety_service_paused_help)).assertExists()
        click("restriction.check")
        compose.runOnIdle { assertEquals(1, checks) }
        writeReport()
        awaitMessage("safety.report.message", R.string.safety_reported)
        press("safety.report.close")
        // An answer the app cannot read is not shown as normal service.
        compose.runOnIdle { restrictions = Restrictions(ServiceState(Service.UNCLEAR)) }
        node("service.state").assertTextEquals(text(R.string.safety_service_unclear))
        compose.runOnIdle { restrictions = Restrictions(ServiceState(Service.RUNNING)) }
        node("restriction.service").assertDoesNotExist()
    }

    @Test fun renewedConsentClosesMemberScreensAndSaysWhatStillWorks() {
        var auth by mutableStateOf(AuthState(AuthPhase.READY, me))
        var current by mutableStateOf<Member?>(member)
        var opened = 0
        compose.setContent { App {
            RestrictionNotices(Restrictions(consent = auth.phase == AuthPhase.CONSENT), { opened++ })
            MemberArea(current, auth.phase == AuthPhase.READY, listOf(inboxScreen), inboxScreen, {}) {
                AuthPanel(auth, false, {}, {}, { _, _ -> }, {}, {})
            }
        } }
        openArrangement()
        node("restriction.consent").assertDoesNotExist()
        val policy = PolicyStatus("2026-12-fictional", listOf("terms-of-use", "privacy-notice", "community-guidelines",
            "synthetic-data-disclosure", "location-sharing-consent"), true)
        compose.runOnIdle {
            auth = AuthState(AuthPhase.CONSENT, me, policy = policy)
            current = current.after(auth) { error("Nobody signs in here") }
            assertNull(current)
            assertTrue(member.viewModelStore.keys().isEmpty())
        }
        compose.onNodeWithText("Groceries needed").assertDoesNotExist()
        node("consent.effect").assertExists()
        node("auth.accept").assertIsNotEnabled()
        click("restriction.consent.open")
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        restrictions = Restrictions(ServiceState(Service.PAUSED, "Pausa ficticia."), consent = true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.width(320.dp).fillMaxHeight()) {
                    App {
                        Column(Modifier.padding(24.dp)) {
                            RestrictionNotices(restrictions, {})
                            RecordSafety(post)
                            SafetyPanel(restrictions)
                            // A dialog takes the phone's own settings, so what it says is also laid out here.
                            ReportForm(Report(post, ReportReason.ABUSE, words), true, safety(member))
                            BlockEffects()
                        }
                    }
                }
            }
        }
        for (tag in listOf("restriction.check", "restriction.consent.open", "safety.report", "safety.block",
            "safety.list.unavailable", "safety.emergency", "safety.reason", "safety.details")) node(tag).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(spanish.getString(R.string.safety_block_clears)).performScrollTo().assertIsDisplayed()
        click("safety.block")
        for (tag in listOf("safety.block.confirm", "safety.block.close")) node(tag).assertIsDisplayed()
    }
}
