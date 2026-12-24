package org.example.patchwork.shell

import android.content.res.Configuration
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.LocaleList
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import java.io.ByteArrayOutputStream
import java.time.Instant
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.listingreview.*
import org.example.patchwork.shell.member.*
import org.example.patchwork.shell.moderation.DeviceLock
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Verification, private files and exact addresses, with a fixture server and a stand-in for the phone's unlock prompt. */
class EvidenceReviewJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private fun fixture(name: String) =
        JSONObject(instrumentation.context.assets.open("$name.json").bufferedReader().use { it.readText() })

    private val server = MockWebServer().apply { start() }
    private val api = MemberApi(server.url("/api").newBuilder().host("127.0.0.1").build().toString(), { "s".repeat(43) }, {})
    private val session = object : AccountSession { override fun signInAgain(notice: String) = Unit }
    private var unlocks = 0
    private val lock = object : DeviceLock {
        override val secure = true
        override fun ask(answer: (Boolean) -> Unit): () -> Unit { unlocks++; answer(true); return {} }
    }
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val screen = MemberScreen("evidenceReview", R.string.evidence_title, evidenceReviewScreen.shown) { EvidenceReviewScreen(it, lock) { now } }
    private val member = checkNotNull(null.after(AuthState(AuthPhase.READY, "did:plc:fictionalreviewer", role = "moderator",
        signedInAt = Instant.now())) { Member(it, api, session) })
    private val queue = fixture("evidence-review-queue")
    private val addresses = fixture("evidence-review-addresses")
    private val decided = fixture("evidence-review-decided")

    @After fun stop() {
        compose.runOnUiThread { member.clear() }
        server.shutdown()
    }

    private fun answer(body: JSONObject, status: Int = 200) =
        server.enqueue(MockResponse().setResponseCode(status).setBody(body.toString()))
    private fun refuse(name: String) = fixture("evidence-review-refusals").getJSONObject(name).let {
        answer(JSONObject().put("error", JSONObject().put("code", it.getString("code"))), it.getInt("status"))
    }
    private fun copy(source: JSONObject, edit: JSONObject.() -> Unit) = JSONObject(source.toString()).apply(edit)
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(what: SemanticsMatcher) =
        compose.waitUntil(10_000) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String) = node(tag).performScrollTo().performClick()
    private fun openItem(index: Int, list: JSONObject) {
        answer(list)
        click("review.open.$index")
        await(hasTestTag("review.look") and isEnabled())
    }
    private fun choose(choice: String, reason: String) {
        click("review.choice")
        node("review.choice.$choice").performClick()
        node("review.reason").performScrollTo().performTextInput(reason)
        click("review.save")
    }
    private fun pdf(): ByteArray {
        val document = PdfDocument()
        document.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create()).let { it.canvas.drawColor(Color.RED); document.finishPage(it) }
        return ByteArrayOutputStream().also { document.writeTo(it); document.close() }.toByteArray()
    }
    private fun files() = listOfNotNull(app.filesDir, app.noBackupFilesDir, app.cacheDir, app.externalCacheDir, app.getExternalFilesDir(null))
        .flatMap { it.walk().filter { file -> file.isFile && !file.name.startsWith("profile") }.toList() }.toSet()

    @Test fun aReviewerReadsEvidenceAndDecidesOneCaseAtATime() {
        answer(queue)
        val before = files()
        compose.setContent {
            MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} } }
        }
        await(hasTestTag("review.open.2"))
        openItem(1, queue)
        // Only the file that passed its scan can be opened, and only inside the app.
        node("review.file.open.1").assertDoesNotExist()
        answer(fixture("attachment-access"))
        server.enqueue(MockResponse().setBody(Buffer().write(pdf())))
        click("review.file.open.0")
        await(hasTestTag("attachments.image"))
        node("review.save").assertDoesNotExist()
        assertEquals("a private file was written to the phone", before, files())
        click("attachments.close")
        await(hasTestTag("review.file.open.0"))
        refuse("fileNotClean")
        click("review.file.open.0")
        await(hasTestTag("review.file.notice"))
        node("review.file.notice").assertTextEquals(app.getString(R.string.attachments_not_ready))

        choose("DENY", "The fictional letter is too old.")
        node("review.question.effect").assertTextEquals(app.getString(R.string.evidence_deny_effect))
        refuse("applicationChanged")
        answer(copy(queue) { getJSONArray("applications").getJSONObject(1).put("updatedAt", "2026-12-02T12:00:00.000Z") })
        node("review.question.confirm").performClick()
        await(hasTestTag("review.notice.CHANGED"))
        await(hasTestTag("review.look") and isEnabled())
        answer(queue)
        click("review.close")
        await(hasTestTag("review.open.2"))

        openItem(2, queue)
        node("review.noChoices").performScrollTo().assertTextEquals(app.getString(R.string.evidence_own))
        answer(queue)
        click("review.close")
        await(hasTestTag("review.open.0"))
        openItem(0, queue)
        choose("REVOKE", "The fictional authority was withdrawn.")
        node("review.question.effect").assertTextEquals(app.getString(R.string.evidence_revoke_organization))
        answer(copy(decided.getJSONObject("application")) { getJSONObject("application").put("status", "revoked") })
        answer(copy(queue) { getJSONArray("applications").remove(0) })
        node("review.question.confirm").performClick()
        await(hasTestTag("review.recorded"))
        // Back in the list. The next case is not open.
        node("review.look").assertDoesNotExist()

        answer(addresses)
        click("review.part")
        node("review.part.ADDRESSES").performClick()
        await(hasTestTag("review.open.1"))
        compose.onNodeWithText("Fictional Way", substring = true).assertDoesNotExist()
        openItem(1, addresses)
        compose.onNodeWithText("7 Fictional Way", substring = true).assertExists()
        node("review.confidential").performScrollTo().assertIsDisplayed()
        click("review.choice")
        node("review.choice.APPROVE").assertDoesNotExist()
        node("review.choice.REJECT").performClick()
        assertEquals(1, unlocks)
    }

    /** On a narrow phone, with large text, in Spanish. */
    @Test fun aNarrowSpanishScreenReachesEveryControl() {
        val spanish = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val context = app.createConfigurationContext(spanish)
        answer(queue)
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalConfiguration provides spanish,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { MemberArea(member, true, listOf(screen), screen, {}) {} }
                }
            }
        }
        await(hasTestTag("review.open.1"))
        openItem(1, queue)
        for (tag in listOf("review.close", "review.file.open.0", "review.file.0", "review.file.1", "review.choice", "review.reason",
            "review.save")) node(tag).performScrollTo().assertIsDisplayed()
        answer(queue)
        click("review.file.0")
        await(hasTestTag("review.look") and isEnabled())
        node("review.close").performScrollTo().assertTextEquals(context.getString(R.string.evidence_back))
        choose("DELETE", "El archivo ficticio es de otra persona.")
        // A dialog is a window of its own. It has the activity's language, not the one set above.
        node("review.question.effect").assertTextEquals(app.getString(R.string.evidence_delete_effect))
        node("review.question.confirm").assertIsDisplayed()
        node("review.question.cancel").assertIsDisplayed()
    }
}
