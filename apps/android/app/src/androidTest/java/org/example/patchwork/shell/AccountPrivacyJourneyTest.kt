package org.example.patchwork.shell

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.LocaleList
import android.os.ParcelFileDescriptor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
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
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.concurrent.thread
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.privacy.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val CANARY = "fictional-private-canary"

/** The account privacy journeys: the real screen, requests and file handling, with a fixture server and file picker. */
class AccountPrivacyJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })
    private fun text(@StringRes id: Int) = app.getString(id)
    private val export = fixture("account-export")
    private val me = export.getJSONObject("subject").getString("did")

    /** The place the person picks. The file stands for storage outside the app, so the scan below skips it. */
    private val picked = File(app.cacheDir, "fixture-picked-place.json")
    private var removable = true
    private val uri = Uri.parse("content://org.example.fixture.documents/document/export")
    private val storage = object : ContentProvider() {
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(picked, ParcelFileDescriptor.parseMode(mode))
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "android:deleteDocument" && removable)
            picked.delete()
            return Bundle()
        }
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/json"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }
    private val resolver = ContentResolver.wrap(storage)
    private val phone = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getContentResolver() = resolver
    }
    private var choice: Uri? = uri
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                assertEquals("patchwork-account-export.json", input)
                if (choice != null) picked.writeBytes(ByteArray(0))
                dispatchResult(requestCode, choice)
            }
        }
    }

    private val server = MockWebServer().apply { start() }
    private var checked = true
    private var signedOut by mutableStateOf<String?>(null)
    private val session = object : AccountSession {
        override fun close(notice: String, request: () -> Closure, done: (Closure) -> Unit) {
            thread {
                val answer = request()
                instrumentation.runOnMainSync { if (answer == Closure.CONFIRMED) signedOut = notice; done(answer) }
            }
        }
        override fun check(done: (Boolean) -> Unit) { if (!checked) signedOut = CLOSURE_UNCONFIRMED; done(checked) }
        override fun signInAgain(notice: String) { signedOut = notice }
    }
    private val member = Member(me, MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(),
        { "s".repeat(43) }, {}), session)

    @Before fun clean() { picked.delete() }
    @After fun stop() {
        compose.runOnUiThread { member.viewModelStore.clear() }
        server.shutdown()
        picked.delete()
    }

    private fun json(body: JSONObject, status: Int = 200) = MockResponse().setResponseCode(status).setBody(body.toString())
    private val offline get() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun open() = compose.setContent {
        CompositionLocalProvider(LocalContext provides phone, LocalActivityResultRegistryOwner provides picker) {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (signedOut == null) MemberArea(member, true, listOf(accountPrivacyScreen), accountPrivacyScreen, {}) {}
                    else AuthPanel(AuthState(code = signedOut), false, {}, {}, { _, _ -> }, {}, {})
                }
            }
        }
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun awaitTag(tag: String) =
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()

    /** No export may be in any place this app writes to. */
    private fun assertNoCopyInTheApp() {
        val places = listOfNotNull(app.dataDir, app.externalCacheDir, app.getExternalFilesDir(null))
        val copies = places.flatMap { it.walkTopDown().filter(File::isFile).toList() }
            .filter { it != picked && String(it.readBytes(), Charsets.ISO_8859_1).contains(CANARY) }
        assertEquals(emptyList<File>(), copies)
    }

    @Test fun anExportLeavesNoCopyInTheAppWhateverHappens() {
        open()
        server.enqueue(json(export))
        click("privacy.export")
        awaitTag("privacy.export.saved")
        assertEquals(export.toString(), picked.readText())
        assertTrue(picked.readText().contains(CANARY))
        assertNoCopyInTheApp()

        // The connection drops halfway.
        server.enqueue(json(export).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        click("privacy.export")
        awaitTag("privacy.export.failure")
        assertFalse(picked.exists())
        node("privacy.export.leftover").assertDoesNotExist()
        assertNoCopyInTheApp()

        // The person cancels the picker: the last message goes and nothing is sent.
        choice = null
        val sent = server.requestCount
        click("privacy.export")
        compose.waitForIdle()
        node("privacy.export.failure").assertDoesNotExist()
        assertEquals(sent, server.requestCount)

        // The chosen place cannot delete, so the person hears about the empty file.
        choice = uri
        removable = false
        server.enqueue(offline)
        click("privacy.export")
        awaitTag("privacy.export.leftover")
        assertEquals(0, picked.length())
        assertNoCopyInTheApp()
    }

    @Test fun aFileThatAlreadyHeldSomethingIsOnlyTouchedOnceWritingStarts() {
        picked.writeText("Fictional earlier file")
        assertTrue(PickedDocument(resolver, uri).discard())
        assertEquals("Fictional earlier file", picked.readText())
        val file = PickedDocument(resolver, uri)
        file.write(CANARY.toByteArray())
        assertEquals(CANARY, picked.readText())
        removable = false
        assertFalse(file.discard())
        assertEquals(0, picked.length())
        removable = true
        assertTrue(file.discard())
        assertFalse(picked.exists())
    }

    @Test fun deletingNeedsConsentAndARecentSignIn() {
        open()
        node("privacy.provider").performScrollTo().assertTextEquals(text(R.string.privacy_provider_help))
        click("privacy.delete")
        node("privacy.account").assertTextContains(me, substring = true)
        node("privacy.confirm").assertIsNotEnabled()
        click("privacy.keep")
        node("privacy.confirm").assertDoesNotExist()
        click("privacy.delete")
        click("privacy.understood")
        val stepUp = fixture("account-closure-refusals").getJSONObject("signInNotRecent")
        server.enqueue(json(JSONObject().put("error", JSONObject().put("code", stepUp.getString("code"))), stepUp.getInt("status")))
        click("privacy.confirm")
        awaitTag("privacy.stepUp")
        click("privacy.signInAgain")
        node("auth.message").assertTextEquals(text(R.string.privacy_sign_in_again))
    }

    @Test fun deactivatingEndsOnTheSignedOutScreen() {
        open()
        click("privacy.deactivate")
        node("privacy.question").assertTextEquals(text(R.string.privacy_deactivate_confirm))
        node("privacy.understood").assertDoesNotExist()
        server.enqueue(json(fixture("account-closed")))
        click("privacy.confirm")
        awaitTag("auth.message")
        node("auth.message").assertTextEquals(text(R.string.privacy_deactivated))
        assertEquals("/api/account/deactivate", server.takeRequest().path)
    }

    @Test fun aLostAnswerSaysNeitherDeletedNorKept() {
        open()
        click("privacy.delete")
        click("privacy.understood")
        server.enqueue(offline)
        click("privacy.confirm")
        awaitTag("privacy.noAnswer")
        node("privacy.keep").assertDoesNotExist()
        node("privacy.confirm").assertTextEquals(text(R.string.privacy_send_again))
        click("privacy.check")
        awaitTag("privacy.stillOpen")
        node("privacy.keep").performScrollTo().assertIsEnabled()
        server.enqueue(offline)
        click("privacy.confirm")
        awaitTag("privacy.noAnswer")
        checked = false
        click("privacy.check")
        awaitTag("auth.message")
        node("auth.message").assertTextEquals(text(R.string.privacy_unconfirmed))
        assertEquals(server.takeRequest().getHeader("Idempotency-Key"), server.takeRequest().getHeader("Idempotency-Key"))
    }

    @Test fun theScreenStaysUsableInSpanishWithLargeTextOnANarrowPhone() {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(configuration)
        val nothing = object : AccountPrivacyActions {
            override fun choose(action: CloseAccount?) {}
            override fun understand(understood: Boolean) {}
            override fun confirm() {}
            override fun check() {}
            override fun signInAgain() {}
        }
        var state by mutableStateOf(AccountPrivacyState())
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        AccountPrivacyPanel(state, me, nothing) {}
                    }
                }
            }
        }
        for (tag in listOf("privacy.export", "privacy.deactivate", "privacy.delete"))
            node(tag).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state = AccountPrivacyState(choice = CloseAccount.DELETE, understood = true,
            step = CloseStep.REFUSED, refusal = STEP_UP) }
        for (tag in listOf("privacy.understood", "privacy.signInAgain", "privacy.keep"))
            node(tag).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { state = state.copy(step = CloseStep.UNKNOWN) }
        node("privacy.noAnswer").performScrollTo().assertTextEquals(context.getString(R.string.privacy_no_answer))
        for (tag in listOf("privacy.check", "privacy.confirm")) node(tag).performScrollTo().assertIsDisplayed()
    }
}
