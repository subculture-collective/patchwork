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
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.ownlistings.*
import org.example.patchwork.shell.saved.LocalSaveMember
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Adding, editing and deleting an own listing: the real screen and requests, answered from the shared fixtures. */
class OwnListingJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    /** Android's JSON has no equality, so compare the values. The app's own times are left out. */
    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().filter { it != "createdAt" && it != "updatedAt" }
            .associateWith { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }
    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private val offline = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private val listing = fixture("own-listing")
    private val uri = listing.getString("uri")
    private val requests = fixture("own-listing-requests")

    private data class Sent(val method: String, val key: String?, val body: JSONObject)
    @Volatile private var change = offline
    private val sent = LinkedBlockingQueue<Sent>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") json(listing)
                else change.also {
                    sent.add(Sent(request.method!!, request.getHeader("Idempotency-Key"),
                        JSONObject(request.body.readUtf8())))
                }
        }
        start()
    }
    private val member = Member("did:plc:alice", MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    private fun await(tag: String) = compose.waitUntil(10_000) { count(tag) > 0 }
    private fun text(id: Int) = instrumentation.targetContext.getString(id)
    /**
     * Uses the control's own action instead of a tap at its position: typing brings the keyboard up some
     * moments later, and a window that shrinks between the scroll and the tap swallows the tap.
     */
    private fun click(tag: String) = node(tag).performScrollTo().assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)
    private fun press(tag: String) = node(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    private fun type(field: String, value: String) =
        node("ownListing.$field").performScrollTo().performTextReplacement(value)
    private fun next(): Sent {
        compose.waitUntil(10_000) { sent.isNotEmpty() }
        return sent.remove()
    }

    /** The two places the feature is reached from, and the form above them, as the app puts them. */
    private fun open(signedIn: Member? = member, own: String = uri) = compose.setContent {
        MaterialTheme {
            CompositionLocalProvider(LocalSaveMember provides signedIn) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AddListing("", "")
                    OwnListingEntry(own)
                }
                signedIn?.let {
                    val model = ownListings(it)
                    OwnListingDialog(model.state, model)
                }
            }
        }
    }

    private fun typeAListing() {
        type("name", "Fictional Corner Pantry")
        type("area", "Fictional North Side")
        type("website", "https://pantry.example.org")
        type("phone", "312-555-0100")
        type("latitude", "41.9")
        type("longitude", "-87.64")
        type("precision", "2")
        type("hours", "Saturdays 9 to 12")
        type("eligibility", "No documents needed")
    }

    @Test fun aSignedOutPersonIsAskedToSignIn() {
        open(signedIn = null)
        node("ownListing.signIn").assertTextEquals(text(R.string.own_listings_sign_in))
        node("ownListing.add").assertDoesNotExist()
        node("ownListing.edit").assertDoesNotExist()
        node("ownListing.delete").assertDoesNotExist()
    }

    @Test fun anotherAccountsListingHasNoEditOrDelete() {
        open(own = "at://did:plc:bob/app.patchwork.directory.resource/fictional-pantry")
        node("ownListing.add").assertExists()
        node("ownListing.edit").assertDoesNotExist()
        node("ownListing.delete").assertDoesNotExist()
    }

    @Test fun aMemberAddsAListingThroughALostConnectionWithoutPublishingItTwice() {
        open()
        click("ownListing.add")
        node("ownListing.public").assertTextEquals(text(R.string.own_listings_public_note))
        click("ownListing.submit")
        node("ownListing.notice").performScrollTo().assertTextEquals(text(R.string.own_listings_check))
        assertTrue(sent.isEmpty())
        typeAListing()

        click("ownListing.submit")
        val first = next()
        await("ownListing.unconfirmed")
        node("ownListing.name").performScrollTo().assertTextContains("Fictional Corner Pantry")
        change = json(fixture("own-listing-published"), 201)
        click("ownListing.submit")
        val second = next()
        assertEquals("POST", second.method)
        assertEquals(first.key, second.key)
        assertEquals(first.body.toString(), second.body.toString())
        assertEquals(plain(requests.getJSONObject("publish")), plain(second.body))
        await("ownListing.done")
        node("ownListing.done").assertTextEquals(text(R.string.own_listings_published))
        click("ownListing.close")
        node("ownListing.done").assertDoesNotExist()
    }

    @Test fun aMemberEditsTheirListing() {
        open()
        click("ownListing.edit")
        await("ownListing.submit")
        node("ownListing.name").performScrollTo().assertTextContains("Fictional Corner Pantry")
        type("name", "Fictional Corner Pantry and Library")
        change = json(fixture("own-listing-saved"))
        click("ownListing.submit")
        val save = next()
        assertEquals("PUT", save.method)
        assertEquals(plain(requests.getJSONObject("save")), plain(save.body))
        await("ownListing.done")
        node("ownListing.done").assertTextEquals(text(R.string.own_listings_saved))
    }

    @Test fun deletingAsksFirst() {
        open()
        click("ownListing.delete")
        await("ownListing.deleteQuestion")
        press("ownListing.keep")
        node("ownListing.deleteQuestion").assertDoesNotExist()
        assertTrue(sent.isEmpty())

        change = MockResponse().setResponseCode(204)
        click("ownListing.delete")
        await("ownListing.deleteQuestion")
        // A delete sends a body, and a successful answer has none.
        press("ownListing.confirmDelete")
        val delete = next()
        assertEquals("DELETE", delete.method)
        assertEquals(plain(requests.getJSONObject("remove")), plain(delete.body))
        await("ownListing.done")
        press("ownListing.close")
        node("ownListing.removed").assertTextEquals(text(R.string.own_listings_deleted))
        node("ownListing.edit").assertDoesNotExist()
    }

    @Test fun leavingWithUnsavedTextAsksBeforeTheBackButtonOrCancelLoseIt() {
        open()
        click("ownListing.add")
        type("name", "Fictional Corner Pantry")
        // Straight to the form's own window: a pressed key goes to whichever window the phone has given focus.
        val form = node("ownListing.submit").fetchSemanticsNode().root as ViewRootForTest
        compose.runOnIdle { form.view.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
        await("ownListing.discardQuestion")
        press("ownListing.keepEditing")
        node("ownListing.name").performScrollTo().assertTextContains("Fictional Corner Pantry")
        click("ownListing.close")
        press("ownListing.discard")
        node("ownListing.submit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun theFormIsSpanishAndUsableAtNarrowWidthAndDoubleTextSize() {
        val model = compose.runOnUiThread {
            OwnListingViewModel(OwnListingsApi(member.api, member.did), { error("No area was searched") })
                .also { it.add("", "") }
        }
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
                    OwnListingPanel(model.state, model,
                        Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState()))
                }
            }
        }
        compose.onNodeWithText("Agregar un recurso").assertExists()
        node("ownListing.locationHelp").performScrollTo().assertIsDisplayed()
        node("ownListing.submit").performScrollTo().assertIsDisplayed().assertIsEnabled()
        node("ownListing.close").performScrollTo().assertIsDisplayed()
    }
}
