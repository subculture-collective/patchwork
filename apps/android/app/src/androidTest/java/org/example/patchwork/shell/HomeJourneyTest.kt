package org.example.patchwork.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.home.*
import org.example.patchwork.shell.listing.ListingAction
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HomeJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() }
    private var down = false
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = if (down) MockResponse().setResponseCode(500).setBody("{}")
                else MockResponse().setBody(fixture(
                    if (request.requestUrl!!.encodedPath.endsWith("/directory")) "discovery-resources-nearby" else "feed-area"))
        }
        start()
    }
    private val cache = File(instrumentation.targetContext.cacheDir, "home-journey")
    private val acted = mutableListOf<ListingAction>()
    private val opened = mutableListOf<HomeLink>()

    @After fun stop() { server.shutdown(); cache.deleteRecursively() }

    private fun model(): HomeViewModel {
        cache.deleteRecursively()
        val geography = bundledGeography(instrumentation.targetContext.assets)
        val repository = PublicDiscoveryRepository("http://127.0.0.1:${server.port}", geography, PublicDiscoveryCache(cache))
        return HomeViewModel({ repository }, { geography.postalArea(it) != null })
    }

    private fun show(state: () -> HomeState, find: (String) -> Unit = {}, retry: () -> Unit = {},
        act: (ListingAction) -> Boolean = { acted.add(it) }) {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    HomePanel(state(), find, retry, { opened.add(it) }, act)
                }
            }
        }
    }

    private fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
    private fun waitFor(tag: String) =
        compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun enter(zip: String) {
        compose.onNodeWithTag("home.zip").performScrollTo().performTextReplacement(zip)
        tap("home.find")
    }

    @Test fun aZipShowsWhatIsNearbyAndLinksIntoTheDirectory() {
        val model = model()
        show({ model.state }, model::find, model::refresh)
        compose.runOnUiThread { model.refresh() }
        waitFor("home.checked")
        compose.onNodeWithText("Near Downtown Chicago").performScrollTo().assertIsDisplayed()

        enter("00000")
        waitFor("home.zip.error")
        compose.onNodeWithTag("home.checked").assertExists()

        enter("60601")
        compose.waitUntil(20_000) { model.state.zip == "60601" && model.state.listings != null }
        compose.onNodeWithTag("home.zip.error").assertDoesNotExist()
        compose.onNodeWithText("Near ZIP 60601").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Fictional Community Kitchen").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Source last checked", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Share spare groceries").performScrollTo().assertIsDisplayed()

        tap("home.place")
        tap("home.request")
        tap("home.directory")
        tap("home.map")
        val (place, request, directory, map) = opened.map { it as HomeLink.Directory }
        assertEquals(nearbyPlaces("60601"), place.query)
        assertEquals("Fictional Community Kitchen", place.card?.title)
        assertEquals(nearbyRequests("60601"), request.query)
        assertEquals("Share spare groceries", request.card?.title)
        assertEquals(HomeLink.Directory(nearbyPlaces("60601")), directory)
        assertEquals(HomeLink.Directory(nearbyPlaces("60601"), map = true), map)

        down = true
        compose.runOnUiThread { model.refresh() }
        waitFor("home.stale")
        compose.onNodeWithText("Fictional Community Kitchen").performScrollTo().assertIsDisplayed()
        enter("01001")
        waitFor("home.error")
        compose.onNodeWithTag("home.empty").assertDoesNotExist()
        down = false
        tap("home.retry")
        waitFor("home.checked")
    }

    @Test fun goingBackFromAHomeLinkKeepsTheDirectoryListLoading() {
        val application = instrumentation.targetContext.applicationContext as android.app.Application
        lateinit var directory: DiscoveryViewModel
        val card = PublicCard("at://did:example:fixture/resource/one", "Fictional Community Kitchen", "", "synthetic")
        instrumentation.runOnMainSync {
            directory = DiscoveryViewModel(application)
            directory.show(nearbyPlaces("60601"), card)
            assertEquals(card, directory.state.selected)
            directory.back()
            assertNull(directory.state.selected)
            assertTrue(directory.state.busy)
        }
        // Whatever answers, or nothing, the list ends with results or an error, never blank.
        compose.waitUntil(30_000) { !directory.state.busy }
        assertEquals(nearbyPlaces("60601"), directory.state.query)
        assertTrue(directory.state.result != null || directory.state.code != null)
    }

    @Test fun crisisLinesAndPolicyLinksWorkWhileNothingHasLoaded() {
        show({ HomeState() })
        compose.onNodeWithTag("home.loading").assertExists()
        for (tag in listOf("crisis.911", "crisis.988", "crisis.211", "home.terms", "home.privacy", "home.guidelines",
            "home.support")) tap(tag)
        assertEquals(listOf("tel:911", "tel:988", "tel:211",
            legalUrl(BuildConfig.API_BASE_URL, "terms"), legalUrl(BuildConfig.API_BASE_URL, "privacy"),
            legalUrl(BuildConfig.API_BASE_URL, "community-guidelines"), SUPPORT_LINK),
            acted.map { (it as ListingAction.Open).link })
    }

    @Test fun aPhoneWithoutADialerOrMailAppIsGivenTheTextToUse() {
        show({ HomeState() }, act = { false })
        tap("crisis.988")
        compose.onNodeWithTag("crisis.unopened").performScrollTo().assertTextContains("988", substring = true)
        tap("home.support")
        compose.onNodeWithTag("home.unopened").performScrollTo().assertTextContains("info@subcult.tv", substring = true)
    }

    @Test fun emptyFailedAndUnreadableRequestsAreDistinct() {
        val now = java.time.Instant.parse("2026-11-16T12:00:00Z")
        var state by mutableStateOf(HomeState("60601", NearbyListings(emptyList(), 0, emptyList(), now)))
        show({ state })
        compose.onNodeWithTag("home.empty").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("home.error").assertDoesNotExist()
        compose.runOnIdle { state = HomeState("60601", NearbyListings(emptyList(), 0, null, now)) }
        compose.onNodeWithTag("home.requests.error").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("home.empty").assertDoesNotExist()
        compose.runOnIdle { state = HomeState("60601", failure = "MAINTENANCE") }
        compose.onNodeWithTag("home.error").performScrollTo().assertTextContains("maintenance", substring = true)
        compose.onNodeWithTag("home.loading").assertDoesNotExist()
        tap("home.ask")
        tap("home.nearby")
        tap("home.offer")
        tap("home.service")
        assertEquals(listOf(HomeLink.Ask, HomeLink.Directory(nearbyRequests("60601")), HomeLink.Volunteer,
            HomeLink.Organizations), opened)
    }
}
