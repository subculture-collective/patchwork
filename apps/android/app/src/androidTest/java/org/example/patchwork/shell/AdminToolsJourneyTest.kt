package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.admintools.*
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.moderation.DeviceLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Invitations, provider links and donations, with a fixture server and a stand-in for the phone's unlock prompt. */
class AdminToolsJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("admin-tools-$name.json").bufferedReader().use { it.readText() })

    private val server = MockWebServer().apply { start() }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})
    private var unlocks = 0
    private val lock = object : DeviceLock {
        override val secure = true
        override fun ask(answer: (Boolean) -> Unit): () -> Unit { unlocks++; answer(true); return {} }
    }
    private val shared = mutableListOf<ListingAction>()
    private val member = signedIn("admin")
    private val invitations = MemberScreen("invitations", R.string.invites_title, invitationsScreen.shown) {
        InvitationsScreen(it, lock) { action -> shared += action; true }
    }
    private val donations = MemberScreen("donations", R.string.donations_title, donationsScreen.shown) { DonationsScreen(it, lock) }
    private val uri = fixture("requests").getJSONObject("createLink").getString("resourceUri")

    private fun signedIn(role: String) = checkNotNull(null.after(AuthState(AuthPhase.READY, "did:plc:fictionaladmin", role = role,
        signedInAt = Instant.now())) { Member(it, api) })

    @After fun stop() {
        compose.runOnUiThread { member.clear() }
        server.shutdown()
    }

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = fixture("refusals").getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(what: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun show(content: @Composable () -> Unit) = compose.setContent {
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }
    }
    private fun text(id: Int, vararg values: Any) = app.getString(id, *values)

    @Test fun anAdministratorMakesSharesAndRevokesAnInvitation() {
        answer(JSONObject().put("invitations", JSONArray()))
        show { MemberArea(member, true, listOf(invitations), invitations, {}) {} }
        await(hasTestTag("invitations.empty"))
        click("invitations.create")
        node("invitations.question.effect").assertTextEquals(text(R.string.invites_create_effect))
        answer(fixture("invitation-created"), 201)
        answer(fixture("invitations"))
        node("invitations.question.confirm").performClick()
        await(hasTestTag("invitations.revoke.0") and isEnabled())
        val url = fixture("invitation-created").getString("url")
        node("invitations.secret").assertTextEquals(url)
        // It goes nowhere until the button is pressed.
        assertTrue(shared.isEmpty())
        click("invitations.share")
        assertEquals(listOf(url), shared.map { (it as ListingAction.Share).url })

        click("invitations.revoke.0")
        answer(fixture("decided").getJSONObject("invitationRevoked"))
        answer(JSONObject().put("invitations", JSONArray().put(fixture("decided").getJSONObject("invitationRevoked").getJSONObject("invitation"))))
        node("invitations.question.confirm").performClick()
        await(hasTestTag("invitations.notice"))
        await(hasTestTag("invitations.refresh") and isEnabled())
        node("invitations.secret").assertDoesNotExist()
        node("invitations.revoke.0").assertDoesNotExist()
        assertEquals(1, unlocks)

        // The role was taken away meanwhile.
        refuse("notAnAdmin")
        click("invitations.refresh")
        await(hasTestTag("invitations.denied"))
        node("invitations.create").assertDoesNotExist()
    }

    @Test fun aReviewerMakesALinkForAProviderAndWithdrawsIt() {
        show { ProviderLinkSection(member, uri, lock) { action -> shared += action; false } }
        // Nothing is read before the section is opened.
        assertEquals(0, server.requestCount)
        answer(JSONObject().put("links", JSONArray()))
        click("provider.open")
        await(hasTestTag("provider.empty"))
        compose.onNodeWithText(text(R.string.provider_help)).assertExists()
        node("provider.create").performScrollTo().assertIsNotEnabled()
        node("provider.recipient").performScrollTo().performTextInput("office@pantry.example")
        node("provider.page").performScrollTo().performTextInput("https://pantry.example/contact")
        click("provider.create")
        refuse("listingClaimed")
        answer(JSONObject().put("links", JSONArray()))
        node("provider.question.confirm").performClick()
        await(hasTestTag("provider.notice"))
        node("provider.notice").assertTextEquals(text(R.string.provider_claimed))
        await(hasTestTag("provider.create") and isEnabled())
        click("provider.create")
        answer(fixture("provider-link-created"))
        answer(fixture("provider-links"))
        node("provider.question.confirm").performClick()
        await(hasTestTag("provider.revoke.0") and isEnabled())
        node("provider.secret").assertTextContains("/confirm-listing#token=" + "0".repeat(64), substring = true)
        click("provider.share")
        node("provider.notShared").assertExists()

        click("provider.revoke.0")
        // The answer is lost, and the list says that nothing happened.
        server.enqueue(MockResponse().setResponseCode(500))
        answer(fixture("provider-links"))
        node("provider.question.confirm").performClick()
        await(hasText(text(R.string.admin_not_yet)))
    }

    @Test fun aModeratorSuspendsDonationsAfterSeeingTheMonthlyGifts() {
        refuse("paymentsOff")
        show { MemberArea(member, true, listOf(donations), donations, {}) {} }
        await(hasTestTag("donations.failure"))
        node("donations.failure").assertTextEquals(text(R.string.donations_off))
        answer(JSONObject().put("recipients", JSONArray()))
        click("donations.refresh")
        await(hasTestTag("donations.empty"))
        answer(fixture("payment-recipients"))
        click("donations.refresh")
        await(hasTestTag("donations.choose.1"))
        answer(fixture("payment-recipients"))
        click("donations.choose.1")
        await(hasTestTag("donations.refresh") and isEnabled())
        node("donations.continue").performScrollTo().assertIsNotEnabled()
        node("donations.reason").performScrollTo().performTextInput("A fictional fundraising report needs review.")
        click("donations.continue")
        node("donations.question.gifts").assertTextContains("2", substring = true)
        assertEquals(0, unlocks)
        answer(fixture("decided").getJSONObject("suspended"))
        answer(fixture("payment-recipients"))
        node("donations.question.confirm").performClick()
        await(hasTestTag("donations.notice"))
        node("donations.notice").assertTextEquals(text(R.string.donations_suspend_done, "Fictional Kitchen"))
        assertEquals(1, unlocks)
        await(hasTestTag("donations.choose.0") and isEnabled())
        answer(fixture("payment-recipients"))
        click("donations.choose.0")
        await(hasTestTag("donations.refresh") and isEnabled())
        node("donations.reason").performScrollTo().performTextInput("Resolved.")
        click("donations.continue")
        node("donations.question.effect").assertTextEquals(text(R.string.donations_restore_effect))
    }

    @Test fun eachToolIsListedOnlyForItsRole() {
        val moderator = signedIn("moderator")
        val person = signedIn("user")
        assertTrue(donationsScreen.shown(moderator) && !invitationsScreen.shown(moderator))
        assertTrue(donationsScreen.shown(member) && invitationsScreen.shown(member))
        assertFalse(donationsScreen.shown(person) || invitationsScreen.shown(person))
    }

    /** On a narrow phone, with large text, in Spanish. */
    @Test fun aNarrowSpanishScreenReachesEveryControl() {
        val spanish = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(spanish)
        answer(fixture("provider-links"))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides spanish,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { ProviderLinkSection(member, uri, lock) { true } }
                }
            }
        }
        click("provider.open")
        await(hasTestTag("provider.revoke.1"))
        node("provider.recipient").performScrollTo().performTextInput("office@pantry.example")
        node("provider.page").performScrollTo().performTextInput("https://pantry.example/contact")
        click("provider.create")
        answer(fixture("provider-link-created"))
        answer(fixture("provider-links"))
        node("provider.question.confirm").performClick()
        await(hasTestTag("provider.secret"))
        for (tag in listOf("provider.copy", "provider.share", "provider.refresh", "provider.recipient", "provider.page", "provider.create",
            "provider.revoke.1")) node(tag).performScrollTo().assertIsDisplayed()
        node("provider.created").assertTextEquals(context.getString(R.string.provider_created))
    }
}
