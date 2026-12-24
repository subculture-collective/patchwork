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
import org.example.patchwork.shell.discovery.*
import org.example.patchwork.shell.saved.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SavedJourneyTest {
    @get:Rule val compose = createComposeRule()

    /** The shared list, as the app decodes it. */
    private val items = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("saved-discovery.json")
        .bufferedReader().use { it.readText() }).getJSONArray("items").let { rows ->
        val geography = bundledGeography(InstrumentationRegistry.getInstrumentation().targetContext.assets)
        List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            SavedItem(row.getString("id"), row.getString("kind"), row.optString("resourceUri"), row.optString("name"),
                row.optJSONObject("search")?.let { openSearch(it) { geography } }, row.getBoolean("alertsEnabled"))
        }
    }

    private val done = mutableListOf<String>()
    private val actions = object : SavedActions {
        override fun reload() { done += "reload" }
        override fun open(id: String) { done += "open ${id.takeLast(1)}" }
        override fun close() { done += "close" }
        override fun setAlerts(id: String, enabled: Boolean) { done += "alerts ${id.takeLast(1)} $enabled" }
        override fun remove(id: String) { done += "remove ${id.takeLast(1)}" }
    }

    private var state by mutableStateOf(SavedState())
    private fun show() = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { SavedPanel(state, actions) }
        }
    }
    private fun tag(name: String) = compose.onNodeWithTag(name)
    private fun item(kind: String, index: Int) = tag("saved.$kind.${items[index].id}")

    @Test fun loadingEmptyAndErrorAreDistinctAndTheAlertIsExplained() {
        state = SavedState(busy = true)
        show()
        tag("saved.loading").assertExists()
        tag("saved.empty").assertDoesNotExist()
        compose.onNodeWithText("one daily notification", substring = true).assertExists()
        compose.onNodeWithText("You find it under Notifications in the Account tab.").assertExists()
        compose.runOnIdle { state = SavedState(loadFailure = R.string.member_offline) }
        tag("saved.empty").assertDoesNotExist()
        tag("saved.retry").performScrollTo().performClick()
        compose.runOnIdle { state = SavedState(emptyList()) }
        tag("saved.error").assertDoesNotExist()
        tag("saved.empty").assertExists()
        assertEquals(listOf("reload"), done)
    }

    @Test fun savedListingsAndSearchesAreOpenedRemovedAndAlerted() {
        state = SavedState(items)
        show()
        compose.onNodeWithText("Saved resources").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Fictional Community Kitchen").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Resource no longer listed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Saved searches").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Saved search · fictional pantry · 60601 · WIC nutrition program · Food & meals")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Saved search · Approximate area · Food bank", substring = true).performScrollTo()
        item("alerts", 0).performScrollTo().assertIsOn().performClick()
        item("alerts", 2).performScrollTo().assertIsOff().performClick()
        item("open", 3).performScrollTo().performClick()
        item("remove", 1).performScrollTo().performClick()
        assertEquals(listOf("alerts 1 false", "alerts 3 true", "open 4", "remove 2"), done)
        compose.runOnIdle { state = state.copy(busy = true) }
        item("remove", 1).performScrollTo().assertIsNotEnabled()
        item("alerts", 0).performScrollTo().assertIsNotEnabled()
    }

    @Test fun theSaveButtonSaysWhyAnAccountIsNeededAndShowsWhatHappened() {
        var status by mutableStateOf(SaveStatus())
        var presses = 0
        compose.setContent {
            MaterialTheme {
                Column { SaveButton(status, R.string.saved_save_search, "saved.save.search") { presses++ } }
            }
        }
        tag("saved.save.search").assertIsEnabled().performClick()
        compose.runOnIdle { status = SaveStatus(message = R.string.saved_sign_in) }
        tag("saved.save.search.message").assertTextContains("private to your account", substring = true)
        compose.runOnIdle { status = SaveStatus(busy = true) }
        tag("saved.save.search").assertIsNotEnabled()
        compose.runOnIdle { status = SaveStatus(saved = true, message = R.string.saved_confirmed) }
        tag("saved.save.search").assertIsNotEnabled().assertTextEquals("Saved")
        assertEquals(1, presses)
    }

    /** Signed out, pressing Save explains instead of saving: there is no member to save for. */
    @Test fun signedOutNothingIsSentAndTheReasonIsShown() {
        compose.setContent { MaterialTheme { Column { SaveListing("at://fictional") } } }
        tag("saved.save.resource").performClick()
        tag("saved.save.resource.message").assertTextContains("Sign in", substring = true)
        tag("saved.save.resource").assertIsEnabled()
    }

    @Test fun aSearchSavedAroundAPointSaysSoAndCanBeCleared() {
        val search = items[3].search!!.query
        var cleared = 0
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DiscoveryPanel(DiscoveryState(search), {}, {}, {}, {}, clearArea = { cleared++ })
                }
            }
        }
        tag("discovery.area.saved").performScrollTo().assertIsDisplayed()
        tag("discovery.radius").performScrollTo().assertIsDisplayed()
        tag("discovery.chip.DISTANCE").performScrollTo().assertIsDisplayed()
        tag("discovery.area.clear").performScrollTo().performClick()
        assertEquals(1, cleared)
    }
}
