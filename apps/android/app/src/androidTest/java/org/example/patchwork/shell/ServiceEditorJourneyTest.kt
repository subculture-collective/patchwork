package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The service editor journey: the real screen and requests, answered from the shared wire fixtures. */
class ServiceEditorJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    /** Android's JSON has no equality, so compare the values. */
    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private fun refusal(name: String) = fixture("listing-edit-refusals").getJSONObject(name).let {
        json(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun listing(change: JSONObject.() -> Unit = {}) =
        json(fixture("listing-detail-full-services").apply { getJSONArray("results").getJSONObject(0).change() })

    private val request = fixture("listing-edit-services-request")
    private val uri = request.getString("resourceUri")
    private val later = "2026-11-17T09:00:00.000Z"

    @Volatile private var read = listing()
    @Volatile private var change = json(fixture("listing-edit-saved"))
    private val sent = LinkedBlockingQueue<JSONObject>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") read
                else change.also { sent.add(JSONObject(request.body.readUtf8())) }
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
    /**
     * Uses the control's own action instead of a tap at its position: typing brings the keyboard up some
     * moments later, and a window that shrinks between the scroll and the tap swallows the tap.
     */
    private fun click(tag: String) = node(tag).performScrollTo().assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)
    private fun type(tag: String, value: String) = node(tag).performScrollTo().performTextReplacement(value)
    private fun shows(tag: String, text: String) = node(tag).performScrollTo().assertTextContains(text, substring = true)
    private fun said(id: Int, vararg values: Any) = instrumentation.targetContext.getString(id, *values)
    private fun next(): JSONObject {
        compose.waitUntil(10_000) { sent.isNotEmpty() }
        return sent.remove()
    }

    private fun openEditor() {
        model
        compose.setContent { MaterialTheme { ListingEditorDialog(model.state, model) } }
        await("listingEditor.save")
    }

    @Test fun aStewardChangesServicesAndSendsOnlyWhatTheyMeant() {
        openEditor()
        node("serviceEditor.sourceNotice").performScrollTo().assertIsDisplayed()
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        // One service is open at a time.
        node("serviceEditor.pantry.cost").assertDoesNotExist()

        click("serviceEditor.pantry.open")
        shows("serviceEditor.pantry.hours.zone", "America/Chicago")
        shows("serviceEditor.pantry.weekly.1.end", "02:00")
        node("serviceEditor.pantry.weekly.1.nextDay").assertExists()
        type("serviceEditor.pantry.cost", "A suggested fictional donation")
        click("serviceEditor.pantry.weekly.add")
        type("serviceEditor.pantry.weekly.3.start", "18:00")
        type("serviceEditor.pantry.weekly.3.end", "20:00")
        click("serviceEditor.pantry.date.add")
        type("serviceEditor.pantry.date.2.date", "20261225")

        click("serviceEditor.hot-meals.open")
        node("serviceEditor.pantry.cost").assertDoesNotExist()
        click("serviceEditor.hot-meals.reconfirm")

        click("serviceEditor.add")
        val id = compose.runOnIdle { model.state.services!!.services.last().id }
        type("serviceEditor.$id.name", "Fictional delivery")
        type("serviceEditor.$id.documents", "Proof of address\nFictional card")
        click("serviceEditor.$id.rules.add")
        type("serviceEditor.$id.rule.0.value", "60")
        type("serviceEditor.$id.rule.0.description", "Age 60 or older")
        node("serviceEditor.$id.reconfirm").assertDoesNotExist()
        click("serviceEditor.$id.close")

        click("serviceEditor.preview.toggle")
        node("serviceEditor.preview").assertExists()
        compose.onNodeWithText("A suggested fictional donation", substring = true).assertExists()
        compose.onNodeWithText("Age 60 or older", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Proof of address, Fictional card", substring = true).assertExists()
        assertTrue(sent.isEmpty())

        click("listingEditor.save")
        assertEquals(plain(JSONObject(request.toString().replace("fictional-delivery", id))), plain(next()))
        await("listingEditor.notice")
        node("listingEditor.notice").performScrollTo()
            .assertTextEquals(said(R.string.listing_editor_updated))
    }

    @Test fun mistakesArePointedToAtTheirEntryAndNothingIsSent() {
        openEditor()
        click("serviceEditor.pantry.open")
        type("serviceEditor.pantry.weekly.0.start", "9am")
        type("serviceEditor.pantry.applicationUrl", "resources.example.test")
        shows("serviceEditor.pantry.weekly.0.start", said(R.string.service_editor_bad_time))
        shows("serviceEditor.pantry.applicationUrl", said(R.string.listing_editor_not_a_link))
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        click("serviceEditor.pantry.close")
        compose.onNodeWithText(said(R.string.service_editor_attention)).assertExists()
        click("serviceEditor.preview.toggle")
        compose.onNodeWithText(said(R.string.service_editor_preview_fix)).assertExists()
        shows("serviceEditor.problem.1", "Fictional pantry")
        click("serviceEditor.problem.1")
        type("serviceEditor.pantry.weekly.0.start", "09:00")
        type("serviceEditor.pantry.applicationUrl", "https://resources.example.test/apply")
        node("serviceEditor.problems").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun removingNamesTheEntryMovesFocusAndAsksBeforeAWholeService() {
        openEditor()
        click("serviceEditor.pantry.open")
        shows("serviceEditor.pantry.weekly.0.remove", "Remove Monday hours 09:00–17:00")
        click("serviceEditor.pantry.weekly.0.remove")
        node("serviceEditor.pantry.weekly.title").assertIsFocused()
        shows("serviceEditor.pantry.date.0.remove", "Remove closure on 2026-11-23")
        click("serviceEditor.pantry.date.0.remove")
        node("serviceEditor.pantry.date.title").assertIsFocused()
        shows("serviceEditor.pantry.rule.0.remove", "Remove requirement 1: Age 18 or older")
        click("serviceEditor.pantry.rule.0.remove")
        node("serviceEditor.pantry.rules.title").assertIsFocused()

        shows("serviceEditor.pantry.remove", "Remove service: Fictional pantry")
        click("serviceEditor.pantry.remove")
        node("serviceEditor.confirm.keep").performClick()
        node("serviceEditor.pantry.name").assertExists()
        click("serviceEditor.pantry.remove")
        node("serviceEditor.confirm.remove").performClick()
        node("serviceEditor.pantry.name").assertDoesNotExist()
        node("serviceEditor.pantry.open").assertDoesNotExist()
        node("serviceEditor.heading").assertIsFocused()

        click("listingEditor.save")
        val services = next().getJSONObject("serviceProfile").getJSONArray("services")
        assertEquals(1, services.length())
        assertEquals("hot-meals", services.getJSONObject(0).getString("id"))
    }

    @Test fun aStaleServiceRevisionKeepsTheTextAndAsksWhichVersion() {
        openEditor()
        click("serviceEditor.pantry.open")
        type("serviceEditor.pantry.cost", "Mine, fictional")
        change = refusal("editServicesChanged")
        read = listing {
            put("updatedAt", later)
            put("serviceProfileRevision", 4)
            getJSONObject("serviceProfile").getJSONArray("services").getJSONObject(0).getJSONObject("cost")
                .put("value", "Theirs, fictional")
        }
        click("listingEditor.save")
        next()
        await("serviceEditor.clash.pantry.keepMine")
        shows("serviceEditor.clash.pantry.published", "Theirs, fictional")
        shows("serviceEditor.clash.pantry.form", "Mine, fictional")
        shows("serviceEditor.pantry.cost", "Mine, fictional")
        node("listingEditor.keep").performScrollTo().assertIsNotEnabled()
        node("listingEditor.save").performScrollTo().assertIsNotEnabled()
        click("listingEditor.reload")
        node("listingEditor.confirm.keep").performClick()

        click("serviceEditor.clash.pantry.keepMine")
        node("serviceEditor.clash.pantry.keepMine").assertIsSelected()
        click("listingEditor.keep")
        node("listingEditor.conflict").assertDoesNotExist()
        change = json(fixture("listing-edit-saved"))
        click("listingEditor.save")
        val saved = next()
        assertEquals(4, saved.getInt("serviceProfileRevision"))
        assertEquals("Mine, fictional", saved.getJSONObject("serviceProfile").getJSONArray("services")
            .getJSONObject(0).getJSONObject("cost").getString("value"))
    }

    @Test fun aLostConnectionKeepsTheServiceText() {
        openEditor()
        click("serviceEditor.pantry.open")
        type("serviceEditor.pantry.cost", "Mine, fictional")
        change = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        click("listingEditor.save")
        next()
        await("listingEditor.notice")
        shows("listingEditor.notice", said(R.string.member_offline))
        shows("serviceEditor.pantry.cost", "Mine, fictional")
    }

    @Test fun serviceDetailsThisAppCannotReadAreKeptAndNotSent() {
        read = listing { getJSONObject("serviceProfile").put("version", 2) }
        openEditor()
        node("serviceEditor.uneditable").performScrollTo().assertIsDisplayed()
        node("serviceEditor.add").assertDoesNotExist()
        type("listingEditor.hours", "Fictional new hours")
        click("listingEditor.save")
        assertFalse(next().has("serviceProfile"))
    }

    @Test fun theServiceFormIsSpanishAndFitsNarrowWidthAtDoubleTextSize() {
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
        click("serviceEditor.pantry.open")
        for ((tag, text) in listOf("serviceEditor.pantry.weekly.0.remove" to "Eliminar horario",
            "serviceEditor.pantry.date.0.remove" to "Eliminar cierre",
            "serviceEditor.pantry.rule.0.remove" to "Eliminar requisito 1",
            "serviceEditor.pantry.remove" to "Eliminar servicio")) {
            shows(tag, text)
            node(tag).assertIsDisplayed()
            assertTrue(tag, node(tag).getUnclippedBoundsInRoot().right <= 320.dp)
        }
        click("serviceEditor.pantry.remove")
        node("serviceEditor.confirm.remove").assertIsDisplayed()
        node("serviceEditor.confirm.keep").assertIsDisplayed()
    }
}
