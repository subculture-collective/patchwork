package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.profile.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The profile journeys: the real screens and requests, answered from the shared wire fixtures. */
class ProfileJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val me = "did:example:mobile-fixture"

    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = instrumentation.targetContext.getString(id)
    private fun json(body: JSONObject, status: Int = 200) =
        MockResponse().setResponseCode(status).setBody(body.toString())
    private val offline = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Volatile private var profile = fixture("volunteer-profile")
    @Volatile private var preferences = fixture("account-preferences-en")
    @Volatile private var change = offline
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.method != "GET" -> change
                request.path!!.startsWith("/api/query/volunteers") -> json(JSONObject().put("hasNextPage", false)
                    .put("results", JSONArray().put(JSONObject().put("authorDid", me).put("uri", profile.getString("uri")))))
                request.path!!.startsWith("/api/at/volunteer-profile") -> json(profile)
                else -> json(preferences)
            }
        }
        start()
    }
    private val member = Member(me, MemberApi(
        server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {}))

    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
    }

    private fun open(screens: List<MemberScreen>) = compose.setContent {
        var open by remember { mutableStateOf<MemberScreen?>(null) }
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                MemberArea(member, true, screens, open, { open = it }) {}
            }
        }
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(matcher: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitTag(tag: String) = await(hasTestTag(tag))
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun type(tag: String, value: String) = node(tag).performScrollTo().performTextReplacement(value)

    @Test fun volunteerProfileJourneyRecoversFromAStaleAndAnOfflineSaveThenDeletes() {
        open(listOf(volunteerProfileScreen, preferencesScreen))
        click("member.volunteer-profile")
        awaitTag("volunteer.name")
        compose.onNodeWithText(text(R.string.volunteer_public_heading)).assertExists()
        compose.onNodeWithText(text(R.string.volunteer_public_help)).assertExists()
        compose.onNodeWithText(text(R.string.volunteer_private_heading)).assertExists()
        compose.onNodeWithText(text(R.string.volunteer_private_help)).assertExists()

        type("volunteer.bio", "Fictional typed bio.")
        change = json(fixture("volunteer-profile-conflict"), 400)
        click("volunteer.save")
        awaitTag("volunteer.conflict")
        node("volunteer.bio").assertTextContains("Fictional typed bio.")

        profile = fixture("volunteer-profile").put("cid", "bafy-fictional-profile-9")
            .apply { getJSONObject("record").put("bio", "Fictional bio from elsewhere.") }
        click("volunteer.loadCurrent")
        await(hasTestTag("volunteer.bio") and hasText("Fictional bio from elsewhere."))
        node("volunteer.conflict").assertDoesNotExist()

        type("volunteer.bio", "Fictional second bio.")
        change = offline
        click("volunteer.save")
        await(hasText(text(R.string.member_offline)))
        node("volunteer.bio").assertTextContains("Fictional second bio.")

        change = json(profile)
        click("volunteer.save")
        await(hasText(text(R.string.volunteer_updated)))

        change = MockResponse().setResponseCode(204)
        click("volunteer.delete")
        node("volunteer.delete.confirm").performClick() // In a dialog, which does not scroll.
        await(hasText(text(R.string.volunteer_deleted)))
        node("volunteer.delete").assertDoesNotExist()
    }

    @Test fun preferencesJourneyChangesTheAppLanguageOnlyOnceTheAccountHasIt() {
        val applied = mutableListOf<String>()
        open(listOf(MemberScreen("preferences", R.string.preferences_title) { signedIn ->
            val model: PreferencesModel = viewModel { PreferencesModel(signedIn.api, { applied += it }) }
            PreferencesPanel(model.state, model::edit, model::chooseLanguage, model::save, model::load)
        }))
        click("member.preferences")
        awaitTag("preferences.language")

        change = json(JSONObject().put("error", JSONObject().put("code",
            fixture("account-preferences-unsupported").getString("expectedErrorCode"))), 400)
        click("preferences.language")
        node("preferences.language.es").performClick()
        await(hasText(text(R.string.preferences_rejected)))
        node("preferences.language").assertTextContains(text(R.string.preferences_english))
        compose.runOnIdle { assertTrue(applied.isEmpty()) }

        change = json(fixture("account-preferences-es"))
        click("preferences.language")
        node("preferences.language.es").performClick()
        awaitTag("preferences.saved")
        node("preferences.language").assertTextContains(text(R.string.preferences_spanish))
        compose.runOnIdle { assertEquals(listOf("es"), applied) }

        change = offline
        click("preferences.noAddress")
        click("preferences.save")
        await(hasText(text(R.string.member_offline)))
        node("preferences.noAddress").assertIsOn()
    }

    @Test fun bothScreensStayUsableInSpanishWithLargeTextOnANarrowPhone() {
        val base = instrumentation.targetContext
        val configuration = Configuration(base.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = base.createConfigurationContext(configuration)
        val form = VolunteerForm(displayName = "Fictional Volunteer", capabilities = listOf("future-capability"),
            availability = "future-availability")
        var volunteer by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        if (volunteer) VolunteerProfilePanel(VolunteerState(form, published = true),
                            {}, {}, {}, {}, {}, {}, {}, {})
                        else PreferencesPanel(PreferencesState(PreferenceValues("future-audience", "es", "hidden", false)),
                            {}, {}, {}, {})
                    }
                }
            }
        }
        // A value from a newer version is named as unrecognized rather than shown as another one.
        node("volunteer.availability").performScrollTo()
            .assertTextContains(context.getString(R.string.volunteer_value_unknown, "future-availability"))
        node("volunteer.capability.future-capability").performScrollTo().assertIsDisplayed().assertIsOn()
        node("volunteer.save").performScrollTo().assertIsDisplayed()
        node("volunteer.delete").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { volunteer = false }
        node("preferences.visibility").performScrollTo()
            .assertTextContains(context.getString(R.string.volunteer_value_unknown, "future-audience"))
        node("preferences.save").performScrollTo().assertIsDisplayed()
    }
}
