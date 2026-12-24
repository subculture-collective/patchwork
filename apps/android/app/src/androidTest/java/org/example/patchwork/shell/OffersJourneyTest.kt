package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.example.patchwork.shell.discovery.PublicCard
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.offers.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Offers from both sides. OffersTest reads the server's own answers into these same states. */
class OffersJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = JSONObject(instrumentation.context.assets.open("$name.json")
        .bufferedReader().use { it.readText() })
    private val uri = "at://did:plc:fictionalowner/app.patchwork.aid.post/groceries"
    private val post = AidPost(uri, "Groceries needed", "A fictional request", "request", "open", "member")
    private fun offer(number: Int, status: String = "pending", received: Boolean = true) =
        Offer("offer-$number", uri, false, received, "Fictional note $number", status, "2026-12-08T12:00:00.000Z")
    private fun Coordination.copy(offers: List<Offer> = this.offers, pickups: List<Pickup> = this.pickups) =
        Coordination(offers, agreements, pickups)
    private val pickup = Pickup(uri, 2, true, "open", 1, 1)
    private val agreement = Agreement("offer-1", uri, "active", "did:plc:fictionalhelper")
    private val received = Coordination(listOf(offer(1, "accepted"), offer(2)), listOf(agreement), listOf(pickup))
    private val owner = OffersState(received, uri = uri, owner = true, post = post)
    private val nothing = Coordination(emptyList(), emptyList(), emptyList())
    private val helper = OffersState(nothing, uri = uri, post = post)

    /** The explanations come from the server's own answer. */
    private val suggestions = fixture("coordination-suggestions").getJSONArray("candidates").let { all ->
        List(all.length()) { index ->
            val one = all.getJSONObject(index)
            val reasons = one.getJSONArray("explanations")
            Suggestion(one.getString("candidateRef"), one.getString("kind"), one.getString("label"),
                List(reasons.length()) { reason(reasons.getString(it)) })
        }
    }

    private val done = mutableListOf<String>()
    private val actions = object : OffersActions {
        override fun reload() { done += "reload" }
        override fun open(uri: String?) { done += "open $uri" }
        override fun note(value: String) {
            done += "note $value"
            // As the view model does. A field whose text is not kept reports the old text when it loses focus.
            state = state.copy(note = value)
        }
        override fun respond() { done += "respond" }
        override fun decide(offer: Offer, decision: Decision) { done += "$decision ${offer.id}" }
        override fun setCapacity(places: Int) { done += "places $places" }
        override fun closePickup() { done += "closePickup" }
        override fun search(languages: String, needs: String) { done += "search $languages|$needs" }
        override fun suggest() { done += "suggest" }
        override fun listing(uri: String?) { done += "listing $uri" }
    }

    private var state by mutableStateOf(OffersState())
    @Composable private fun Panel() = OffersPanel(state, actions, { done += "profile" }) { Text(it, Modifier.testTag("listing")) }
    private fun show(first: OffersState) {
        state = first
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { Panel() } } }
    }
    private fun tag(name: String) = compose.onNodeWithTag("offers.$name")
    private fun press(name: String) = tag(name).performScrollTo().performClick()
    private fun now(next: OffersState) = compose.runOnIdle { state = next }
    private fun text(id: Int, vararg values: Any) = instrumentation.targetContext.getString(id, *values)
    private fun gone(vararg names: String) = names.forEach { tag(it).assertDoesNotExist() }

    @Test fun loadingEmptyErrorAndTheListAreDistinct() {
        show(OffersState(busy = true))
        tag("loading").assertExists()
        tag("refresh").assertIsNotEnabled()
        gone("own.none", "sent.none")
        now(OffersState(loadFailure = R.string.member_offline))
        tag("error").assertExists()
        gone("own.none", "sent.none")
        press("refresh")
        now(OffersState(nothing))
        tag("own.none").assertExists()
        tag("sent.none").assertExists()
        now(OffersState(received.copy(offers = received.offers + offer(3, received = false)), mapOf(uri to "Groceries needed")))
        press("own")
        press("sent")
        assertEquals(listOf("reload", "open $uri", "open $uri"), done)
    }

    @Test fun aMemberOffersHelpAndCanWithdrawIt() {
        show(helper)
        gone("answer", "accept", "capacity", "suggest", "profile")
        tag("note").performScrollTo().performTextInput("Tuesday")
        press("respond")
        now(helper.copy(mine = nothing.copy(offers = listOf(offer(3, received = false))), notice = R.string.offers_sent))
        tag("notice").assertTextEquals(text(R.string.offers_sent))
        gone("respond", "note")
        press("withdraw")
        assertEquals(listOf("note Tuesday", "respond", "WITHDRAW offer-3"), done)
        // Accepted: it says what comes next and offers nothing the app cannot do.
        now(helper.copy(mine = Coordination(listOf(offer(1, "accepted", false)), listOf(agreement), emptyList())))
        tag("next").assertExists()
        gone("respond", "withdraw")
        // Declined: the member can offer again.
        now(helper.copy(mine = nothing.copy(offers = listOf(offer(3, "declined", false)))))
        tag("answer").assertExists()
        tag("respond").assertExists()
        now(helper.copy(busy = true))
        tag("respond").assertIsNotEnabled()
        tag("note").assertIsNotEnabled()
    }

    @Test fun aNoteSurvivesARefusedOrLostAnswer() {
        show(helper)
        tag("note").performScrollTo().performTextInput("Tuesday")
        press("respond")
        val typed = helper.copy(note = "Tuesday")
        now(typed.copy(busy = true))
        tag("note").assertIsNotEnabled()
        // The list could not be read again, so the field is gone for a while.
        now(typed.copy(mine = null, post = null, notice = R.string.offers_unconfirmed, loadFailure = R.string.member_offline))
        gone("note")
        for (notice in listOf(R.string.offers_unconfirmed, R.string.offers_refused_moderation)) {
            now(typed.copy(notice = notice))
            tag("note").assertTextContains("Tuesday")
        }
        // Nothing but the typing itself changed the note.
        assertEquals(listOf("note Tuesday", "respond"), done)
        compose.runOnIdle { assertEquals("Tuesday", state.note) }
    }

    @Test fun someoneWhoMayNotRespondSeesWhy() {
        show(helper.copy(notice = R.string.offers_refused_profile, needsProfile = true, note = "Fictional note"))
        tag("note").performScrollTo().assertTextContains("Fictional note")
        press("profile")
        assertEquals(listOf("profile"), done)
        for ((closed, reason) in listOf(post.copy(status = "resolved") to R.string.offers_ended_request,
            post.copy(type = "offer", status = "in-progress") to R.string.offers_ended_offer,
            post.copy(origin = "synthetic") to R.string.offers_demo_request,
            post.copy(status = "future") to R.string.offers_unknown_post)) {
            now(helper.copy(post = closed))
            tag("closed").assertTextEquals(text(reason))
            gone("respond", "note")
        }
        now(helper.copy(post = post.copy(status = "in-progress")))
        tag("inProgress").assertExists()
        tag("respond").assertExists()
        for (refusal in listOf(R.string.offers_refused_blocked, R.string.offers_refused_moderation, R.string.offers_refused_deactivated)) {
            now(helper.copy(notice = refusal))
            tag("notice").assertTextEquals(text(refusal))
            gone("answer")
        }
        now(helper.copy(post = null, gone = true))
        tag("gone").assertExists()
        gone("respond", "note")
        // Without the server's answer nothing can be sent.
        now(OffersState(uri = uri, loadFailure = R.string.member_offline))
        tag("error").assertExists()
        gone("respond", "note")
    }

    @Test fun anOwnerAcceptsOnlyAfterASecondPress() {
        show(owner)
        compose.onAllNodesWithTag("offers.received").assertCountEquals(2)
        tag("next").assertExists()
        press("accept")
        tag("accept.cancel").performClick()
        tag("accept.confirm").assertDoesNotExist()
        assertEquals(emptyList<String>(), done)
        press("accept")
        tag("accept.confirm").performClick()
        press("decline")
        assertEquals(listOf("ACCEPT offer-2", "DECLINE offer-2"), done)
        now(owner.copy(busy = true))
        for (name in listOf("accept", "decline", "capacity", "suggest")) tag(name).performScrollTo().assertIsNotEnabled()
    }

    @Test fun aDecisionThatWentStaleLeavesWithItsQuestion() {
        show(owner)
        press("accept")
        tag("accept.confirm").assertExists()
        now(owner.copy(mine = received.copy(offers = listOf(offer(1, "accepted"), offer(2, "cancelled"))), notice = R.string.offers_refused_stale))
        gone("accept.confirm", "accept", "decline")
        tag("notice").assertTextEquals(text(R.string.offers_refused_stale))
        now(OffersState(uri = uri, owner = true, notice = R.string.offers_refused_stale, loadFailure = R.string.member_offline))
        gone("received", "capacity", "suggest")
    }

    @Test fun aPickupShowsItsPlacesAndStopsWhenFull() {
        show(owner)
        tag("places").assertTextEquals(text(R.string.offers_places, 1, 2, 1))
        // Someone is helping, so it cannot be closed yet.
        tag("pickup.close").performScrollTo().assertIsNotEnabled()
        tag("capacity.save").assertIsNotEnabled()
        press("capacity")
        tag("capacity.3").performScrollTo().performClick()
        press("capacity.save")
        assertEquals(listOf("places 3"), done)
        now(owner.copy(mine = received.copy(pickups = listOf(pickup.copy(occupied = 2, active = 2)))))
        tag("full").assertExists()
        tag("accept").performScrollTo().assertIsNotEnabled()
        tag("decline").assertIsEnabled()
        now(owner.copy(mine = received.copy(pickups = listOf(pickup.copy(occupied = 1, active = 0)))))
        press("pickup.close")
        tag("pickup.close.confirm").performClick()
        assertEquals("closePickup", done.last())
        // A state a later server may send.
        now(owner.copy(mine = received.copy(pickups = listOf(pickup.copy(status = "future")))))
        tag("pickup.unknown").assertExists()
        gone("capacity", "capacity.save", "pickup.close", "suggest")
        now(owner.copy(mine = received.copy(pickups = listOf(pickup.copy(status = "resolved")))))
        gone("capacity", "suggest", "pickup.unknown")
    }

    @Test fun suggestionsGiveReasonsAndAssignNobody() {
        show(owner)
        tag("suggested.help").assertTextEquals(text(R.string.offers_suggested_help))
        gone("suggested.none", "suggestion")
        press("suggest")
        now(owner.copy(suggestions = emptyList()))
        tag("suggested.none").assertExists()
        now(owner.copy(suggestions = suggestions))
        compose.onAllNodesWithTag("offers.suggestion").assertCountEquals(2)
        tag("cannotAsk").assertExists()
        compose.onNodeWithText(text(R.string.offers_volunteer, 1)).assertExists()
        compose.onNodeWithText(text(R.string.offers_reason_languages, "es")).assertExists()
        compose.onNodeWithText(text(R.string.offers_reason_not_verified)).assertExists()
        // The number the server ranks by is never shown.
        compose.onAllNodesWithText("0.88", substring = true).assertCountEquals(0)
        press("listing")
        val listing = suggestions.single { it.kind == "resource" }.ref
        assertEquals(listOf("suggest", "listing $listing"), done)
        now(owner.copy(suggestions = suggestions, listing = listing))
        compose.onNodeWithTag("listing").assertTextEquals(listing)
        tag("back").performClick()
        assertEquals("listing null", done.last())
    }

    @Test fun aPublicPostLeadsToItsOffersOrSaysWhyNot() {
        var card by mutableStateOf(PublicCard(uri, "Groceries needed", "", "member", "open", postType = "request"))
        compose.setContent { MaterialTheme { Column { RespondEntry(card) { done += "respond $it" } } } }
        val button = compose.onNodeWithTag("respond.open")
        button.assertTextEquals(text(R.string.offers_offer)).performClick()
        compose.runOnIdle { card = card.copy(postType = "offer") }
        button.assertTextEquals(text(R.string.offers_ask))
        compose.runOnIdle { card = card.copy(origin = "synthetic") }
        button.assertDoesNotExist()
        compose.onNodeWithTag("respond.closed").assertTextEquals(text(R.string.offers_demo_offer))
        compose.runOnIdle { card = card.copy(origin = "member", postType = "request", status = "resolved") }
        compose.onNodeWithTag("respond.closed").assertTextEquals(text(R.string.offers_ended_request))
        assertEquals(listOf("respond $uri"), done)
    }

    @Test fun answeringOpensTheOffersScreenInTheAccountTab() {
        // Stands in for the real screen, which needs a session. The links are the shell's own.
        compose.setContent {
            MaterialTheme {
                PatchworkShell(emptyList(), homeContent = {
                    val links = LocalMemberLinks.current
                    Text(links.post ?: "none", Modifier.testTag("waiting").clickable { links.openPost(uri) })
                })
            }
        }
        compose.onNodeWithTag("waiting").assertTextEquals("none").performClick()
        compose.onNodeWithTag("tab.account").assertIsSelected()
        compose.onNodeWithTag("waiting").assertDoesNotExist()
        compose.onNodeWithTag("tab.browse").performClick()
        compose.onNodeWithTag("waiting").assertTextEquals(uri)
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = owner.copy(suggestions = suggestions)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { Panel() }
                    }
                }
            }
        }
        for (name in listOf("back", "refresh", "accept", "decline", "capacity", "capacity.save", "pickup.close",
            "languages", "needs", "suggest", "listing")) tag(name).performScrollTo().assertIsDisplayed()
        press("accept")
        tag("accept.confirm").assertIsDisplayed()
        tag("accept.cancel").assertIsDisplayed().performClick()
        now(helper.copy(needsProfile = true))
        for (name in listOf("note", "profile", "respond")) tag(name).performScrollTo().assertIsDisplayed()
        now(helper.copy(mine = nothing.copy(offers = listOf(offer(3, received = false)))))
        tag("withdraw").performScrollTo().assertIsDisplayed()
    }
}
