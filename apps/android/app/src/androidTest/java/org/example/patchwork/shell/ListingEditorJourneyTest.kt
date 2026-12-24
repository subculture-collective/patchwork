package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.LinkedBlockingQueue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.listingeditor.*
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.stewardship.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The listing editor journey: the real screen and requests, answered from the shared wire fixtures. */
class ListingEditorJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    /** Android's JSON has no equality, so compare the values. */
    private fun plain(value: Any?): Any? = if (value is JSONObject) value.keys().asSequence().associateWith { plain(value.get(it)) }
        else value
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private fun refusal(name: String) = fixture("listing-edit-refusals").getJSONObject(name).let {
        json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private val offline = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private val request = fixture("listing-edit-request")
    private val uri = request.getString("resourceUri")
    private val newHours = request.getString("openHours")
    private val later = "2026-11-17T09:00:00.000Z"
    private fun listing(change: JSONObject.() -> Unit = {}) =
        json(fixture("listing-detail").apply { getJSONArray("results").getJSONObject(0).change() })

    @Volatile private var read = listing()
    @Volatile private var change = offline
    private val sent = LinkedBlockingQueue<Pair<String?, JSONObject>>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") read
                else change.also { sent.add(request.getHeader("Idempotency-Key") to JSONObject(request.body.readUtf8())) }
        }
        start()
    }
    private val member = Member("did:example:mobile-fixture", MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))
    private val model by lazy {
        compose.runOnUiThread { ListingEditorViewModel(ListingEditorApi(member.api)).also { it.open(uri) } }
    }

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    private fun await(tag: String) = compose.waitUntil(10_000) { count(tag) > 0 }
    private fun idle() = compose.waitUntil(10_000) { !model.state.busy }
    /**
     * Uses the control's own action instead of a tap at its position: typing brings the keyboard up some
     * moments later, and a window that shrinks between the scroll and the tap swallows the tap.
     */
    private fun click(tag: String) = node(tag).performScrollTo().assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)
    private fun type(tag: String, value: String) = node(tag).performScrollTo().performTextReplacement(value)
    private fun next(): Pair<String?, JSONObject> {
        compose.waitUntil(10_000) { sent.isNotEmpty() }
        return sent.remove()
    }

    private fun openEditor() {
        model
        compose.setContent { MaterialTheme { ListingEditorDialog(model.state, model) } }
        await("listingEditor.save")
    }

    @Test fun aStewardCorrectsTheHoursThroughALostConnectionAndSeesThemPublished() {
        openEditor()
        node("listingEditor.hours").performScrollTo().assertTextContains("Tuesdays, 10 to 2 (fictional).")
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        type("listingEditor.website", "example.test")
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        type("listingEditor.website", "https://resources.example.test/info")
        type("listingEditor.name", "")
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        type("listingEditor.name", "Fictional Community Kitchen")
        type("listingEditor.hours", newHours)

        click("listingEditor.save")
        val first = next()
        assertEquals(plain(request), plain(first.second))
        await("listingEditor.notice")
        node("listingEditor.hours").performScrollTo().assertTextContains(newHours)
        assertTrue(sent.isEmpty())

        change = json(fixture("listing-edit-saved"))
        read = listing { put("updatedAt", later); put("openHours", newHours) }
        click("listingEditor.save")
        assertEquals(first.first, next().first)
        idle()
        node("listingEditor.notice").performScrollTo().assertTextEquals(
            instrumentation.targetContext.getString(R.string.listing_editor_updated))
        node("listingEditor.hours").performScrollTo().assertTextContains(newHours)
        click("listingEditor.close")
        node("listingEditor.save").assertDoesNotExist()
    }

    @Test fun aListingChangedMeanwhileKeepsTheTextUntilTheStewardDecides() {
        openEditor()
        type("listingEditor.hours", newHours)
        change = refusal("editChanged")
        read = listing {
            put("updatedAt", later)
            getJSONObject("contact").put("phone", "+1-202-555-0199")
        }
        click("listingEditor.save")
        next()
        await("listingEditor.keep")
        node("listingEditor.differs.hours").performScrollTo().assertIsDisplayed()
        node("listingEditor.differs.phone").performScrollTo().assertIsDisplayed()
        node("listingEditor.differs.name").assertDoesNotExist()
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        click("listingEditor.reload")
        node("listingEditor.confirm.keep").performClick()
        node("listingEditor.hours").performScrollTo().assertTextContains(newHours)

        click("listingEditor.keep")
        node("listingEditor.conflict").assertDoesNotExist()
        node("listingEditor.phone").performScrollTo().assertTextContains("+1-202-555-0199")
        change = json(fixture("listing-edit-saved"))
        click("listingEditor.save")
        val saved = next().second
        assertEquals(later, saved.getString("expectedUpdatedAt"))
        assertEquals(newHours, saved.getString("openHours"))
    }

    @Test fun theLastButtonOfAFormLongerThanTheScreenCanBeScrolledIntoView() {
        openEditor()
        node("listingEditor.close").performScrollTo().assertIsDisplayed()
    }

    @Test fun leavingWithUnsavedTextAsksBeforeTheBackButtonOrCancelLoseIt() {
        openEditor()
        compose.runOnIdle { model.edit(ListingField.HOURS, newHours) }
        // Straight to the editor's own window: a pressed key goes to whichever window the phone has given focus.
        val editor = node("listingEditor.save").fetchSemanticsNode().root as ViewRootForTest
        compose.runOnIdle { editor.view.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
        await("listingEditor.confirm")
        node("listingEditor.confirm.keep").performClick()
        node("listingEditor.hours").performScrollTo().assertTextContains(newHours)
        click("listingEditor.close")
        node("listingEditor.confirm.discard").performClick()
        node("listingEditor.save").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun aRefusalIsShownWithTheTextStillThere() {
        openEditor()
        type("listingEditor.hours", newHours)
        change = refusal("editUnverified")
        click("listingEditor.save")
        next()
        await("listingEditor.notice")
        node("listingEditor.notice").performScrollTo().assertTextEquals(
            instrumentation.targetContext.getString(R.string.listing_editor_verification_required))
        node("listingEditor.hours").performScrollTo().assertTextContains(newHours)
    }

    @Test fun onlyAnApprovedClaimOfAnOwnerOrAdminShowsTheEditButton() {
        val claimed = object : ClaimActions {
            override fun retry() = Unit
            override fun start() = Unit
            override fun chooseOrganization(id: String) = Unit
            override fun editEvidence(value: String) = Unit
            override fun submit() = Unit
            override fun cancel() = Unit
        }
        fun claim(status: String, canEdit: Boolean) =
            Claim("claim", uri, "organization", "Fictional Tool Library", member.did, status, "", "", canEdit)
        var state by mutableStateOf(ClaimState(uri, listOf(claim("approved", true))))
        var opened = 0
        compose.setContent { MaterialTheme { Column { ClaimPanel(state, "claimed", claimed) { opened++ } } } }
        node("claim.edit").performClick()
        assertEquals(1, opened)
        for (other in listOf(claim("approved", false), claim("pending", true), claim("revoked", true))) {
            compose.runOnIdle { state = ClaimState(uri, listOf(other)) }
            node("claim.edit").assertDoesNotExist()
        }
    }

    @Test fun theFormIsSpanishAndUsableAtNarrowWidthAndDoubleTextSize() {
        model
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply {
                setLocales(LocaleList.forLanguageTags("es"))
                fontScale = 2f
            }
            CompositionLocalProvider(
                LocalContext provides LocalContext.current.createConfigurationContext(configuration),
                LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)
            ) {
                MaterialTheme {
                    ListingEditorPanel(model.state, model,
                        Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState()))
                }
            }
        }
        await("listingEditor.save")
        compose.onNodeWithText("Horario habitual").assertExists()
        type("listingEditor.hours", newHours)
        node("listingEditor.save").performScrollTo().assertIsDisplayed().assertIsEnabled()
        node("listingEditor.close").performScrollTo().assertIsDisplayed().performClick()
        node("listingEditor.confirm.discard").assertIsDisplayed()
        node("listingEditor.confirm.keep").assertIsDisplayed()
    }
}
