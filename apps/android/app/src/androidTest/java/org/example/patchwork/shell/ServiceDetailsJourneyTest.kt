package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import org.example.patchwork.shell.listing.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ServiceDetailsJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val uri = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"
    /** Monday noon where the fictional pantry is. */
    private val monday = Instant.parse("2026-11-16T18:00:00Z")
    private val actions = mutableListOf<ListingAction>()

    private fun state(name: String = "listing-detail-services", change: (JSONObject) -> Unit = {}): ListingState {
        val body = JSONObject(InstrumentationRegistry.getInstrumentation().context.assets.open("$name.json")
            .bufferedReader().use { it.readText() })
        change(body.getJSONArray("results").getJSONObject(0))
        return ListingState(ListingTarget(uri, "all"), ListingDecoder.decode(body, uri, monday))
    }

    private fun services(row: JSONObject) = row.getJSONObject("serviceProfile").getJSONArray("services").getJSONObject(0)

    @Composable
    private fun Page(state: ListingState, clock: Instant) {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ListingPanel(state, "https://web.example.test", {}, { actions.add(it) }, {}) { clock }
            }
        }
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag).performScrollTo()
    private fun says(tag: String, text: String) = node(tag).assertTextContains(text, substring = true)
    private fun press(tag: String) = node(tag).performClick()
    private fun type(tag: String, text: String) = node(tag).performTextReplacement(text)
    private fun answer(question: String, choice: String) {
        press("services.question.$question")
        compose.onNodeWithTag("services.question.$question.$choice").performClick()
    }

    @Test fun serviceDetailsShowHoursRequirementsAndSources() {
        compose.setContent { Page(state(), monday) }
        says("services.pantry.schedule", "Scheduled open now")
        compose.onNodeWithTag("services.pantry.next").assertDoesNotExist()
        compose.onNodeWithTag("services.pantry.changed").assertDoesNotExist()
        says("services.pantry.part.0", "America/Chicago")
        says("services.pantry.part.0", "Monday: 09:00–17:00")
        says("services.pantry.part.0", "Thursday: 22:00–02:00 · ends the following day")
        says("services.pantry.part.0", "Closed on")
        says("services.pantry.part.0", "Special hours on")
        says("services.pantry.part.1", "Requirements: Bring a fictional card. · Needs confirmation")
        says("services.pantry.part.2", "Cost: Free")
        node("services.pantry.part.2").assert(!hasText("Needs confirmation", substring = true))
        says("services.pantry.part.5", "Appointments: Appointment required")
        compose.onAllNodes(hasText("Confirmed ", substring = true)).onFirst().assertExists()
        press("services.pantry.source.2")
        press("services.pantry.apply")
        press("listing.print")
        compose.runOnIdle {
            assertEquals(ListingAction.Open("https://resources.example.test/source"), actions[0])
            assertEquals(ListingAction.Open("https://resources.example.test/apply"), actions[1])
            val page = (actions[2] as ListingAction.Print).page.html()
            assertTrue(page.contains("Fictional pantry"))
            assertTrue(page.contains("Bring a fictional card. · Needs confirmation"))
            // Paper cannot say later that a service is no longer open.
            assertFalse(page.contains("Scheduled open now"))
        }
    }

    @Test fun eligibilityCheckExplainsEachRuleAndForgetsItsAnswers() {
        compose.setContent { Page(state(), monday) }
        compose.onNodeWithTag("services.pantry.match").assertDoesNotExist()
        press("services.check")
        says("services.temporary", "not sent or saved")
        // The expired veteran rule is not asked.
        compose.onNodeWithTag("services.question.veteran").assertDoesNotExist()
        says("services.pantry.match", "More information needed")
        type("services.question.ageYears", "17")
        says("services.pantry.match", "A published requirement is not met")
        says("services.pantry.rule.0", "Age 18 or older · Does not match your answer")
        says("services.pantry.rule.1", "Lives in Illinois · Unknown")
        says("services.pantry.rule.2", "Unknown · Needs confirmation")
        type("services.question.ageYears", "forty")
        says("services.question.ageYears", "Enter a number")
        says("services.pantry.rule.0", "Unknown")
        type("services.question.ageYears", "40")
        type("services.question.state", "il")
        says("services.pantry.rule.0", "Matches your answer")
        says("services.pantry.rule.1", "Matches your answer")
        says("services.pantry.match", "More information needed")
        press("services.clear")
        says("services.pantry.rule.0", "Unknown")
        type("services.question.ageYears", "40")
        press("services.check")
        compose.onNodeWithTag("services.pantry.match").assertDoesNotExist()
        press("services.check")
        says("services.pantry.rule.0", "Unknown")
    }

    @Test fun answersToCurrentRulesCanMatchAndARuleThisAppCannotReadStopsThat() {
        fun current(row: JSONObject) { services(row).getJSONArray("eligibility").remove(2) }
        var shown by mutableStateOf(state { current(it) })
        compose.setContent { Page(shown, monday) }
        press("services.check")
        type("services.question.ageYears", "40")
        type("services.question.state", "IL")
        says("services.pantry.match", "Potential match — confirm with the provider")
        compose.runOnIdle {
            shown = state { row ->
                current(row)
                val rules = services(row).getJSONArray("eligibility")
                rules.put(JSONObject(rules.getJSONObject(0).toString()).put("question", "residency"))
            }
        }
        says("services.pantry.match", "More information needed")
        says("services.pantry.rule.2", "Check with the provider")
        says("services.pantry.incomplete", "Check with the provider")
    }

    @Test fun closuresExpiredAndUnknownDetailsAreNeverShownAsCurrent() {
        var clock by mutableStateOf(Instant.parse("2026-11-23T18:00:00Z"))
        var shown by mutableStateOf(state())
        compose.setContent { Page(shown, clock) }
        says("services.pantry.schedule", "Scheduled closed now")
        says("services.pantry.changed", "temporary hours")
        says("services.pantry.next", "America/Chicago")
        compose.runOnIdle { clock = Instant.parse("2027-01-01T18:00:00Z") }
        says("services.pantry.schedule", "Current service hours unknown")
        says("services.pantry.part.0", "Needs confirmation")
        says("services.pantry.part.2", "Cost: Free · Needs confirmation")
        says("services.pantry.part.6", "Needs confirmation")
        compose.onNodeWithTag("services.pantry.apply").assertDoesNotExist()
        compose.onNodeWithTag("services.check").assertDoesNotExist()
        compose.onNodeWithTag("services.pantry.next").assertDoesNotExist()
        compose.runOnIdle {
            clock = monday
            shown = state { services(it).getJSONObject("hours").getJSONObject("value").put("timezone", "Mars/Olympus") }
        }
        says("services.pantry.schedule", "Current service hours unknown")
        says("services.pantry.incomplete", "Check with the provider")
        compose.runOnIdle { shown = state("listing-detail-reviewed-services") }
        says("services.fromWebsite", "provider's website")
        says("services.pantry.schedule", "Current service hours unknown")
        compose.runOnIdle { shown = state("listing-detail") }
        compose.onNodeWithTag("services.heading").assertDoesNotExist()
    }

    @Test fun savedInstanceStateHoldsNoAnswers() {
        val registry = SaveableStateRegistry(null) { true }
        compose.setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                // Shows that this test sees what a screen does save.
                rememberSaveable { mutableStateOf("saved-canary") }
                Page(state(), monday)
            }
        }
        press("services.check")
        type("services.question.ageYears", "417193")
        type("services.question.state", "ZQ")
        says("services.pantry.rule.0", "Matches your answer")
        val saved = compose.runOnIdle { registry.performSave().toString() }
        assertTrue(saved, saved.contains("saved-canary"))
        assertFalse(saved, saved.contains("417193"))
        assertFalse(saved, saved.contains("ZQ"))
    }

    @Test fun serviceControlsAreReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Box(Modifier.width(320.dp).fillMaxHeight()) { Page(state(), monday) }
            }
        }
        says("services.pantry.schedule", "Horario de atención ahora")
        press("services.check")
        listOf("services.check", "services.question.ageYears", "services.question.state", "services.clear",
            "services.pantry.apply", "services.pantry.match", "services.pantry.rule.2.source")
            .forEach { node(it).assertIsDisplayed() }
    }
}
