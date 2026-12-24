package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.LocaleList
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
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.example.patchwork.shell.auth.NativeSession
import org.example.patchwork.shell.auth.ProtectedSessionStore
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.posting.*
import org.example.patchwork.shell.storage.ProtectedFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class PostingJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val did = "did:plc:fictionaljourney"
    private val canary = "FICTIONAL-CANARY purple giraffe 4417"
    private val path get() = File(context.noBackupFilesDir, "member-post-draft-v1")

    /** A new instance reads what an earlier one wrote, as after a restart. */
    private fun store() = PostDraftStore(ProtectedFile(context, "member-post-draft-v1", 64 * 1024)).apply { keepOnly(did) }

    @Before @After fun clear() { path.delete() }

    @Test fun draftIsEncryptedOutsideBackupsAndSurvivesARestart() {
        val draft = PostingDraft(title = canary, description = canary, tagsText = canary, postalCode = "60601")
        assertTrue(store().save(did, draft))
        assertTrue(path.isFile)
        context.dataDir.walkTopDown().filter { it.isFile }.forEach { file ->
            val content = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(file.name, content.contains(canary) || content.contains(did))
            assertFalse(file.name.contains(did) || file.name.contains("giraffe"))
        }
        assertEquals(draft, store().load(did))

        // The session and the draft have their own keys and files.
        val sessions = ProtectedSessionStore(context)
        sessions.write(NativeSession("s".repeat(43), Instant.parse("2026-11-16T13:00:00Z"), "https://api.example.test"))
        store().forget()
        assertNotNull(sessions.read())
        assertFalse(path.exists())
        assertTrue(store().save(did, draft))
        sessions.clear()
        assertEquals(draft, store().load(did))

        val bytes = path.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        path.writeBytes(bytes)
        assertNull(store().load(did))
        assertFalse(path.exists())
    }

    // Nothing listens here, so every request ends without an answer.
    private val unreachable = MemberApi("http://127.0.0.1:9/api", { "s".repeat(43) }, {})

    /** The store of the newest model. Reading through another one during a save would lose the save. */
    private lateinit var modelStore: PostDraftStore
    private fun model() = PostingViewModel(did, PostsApi(unreachable, did), store().also { modelStore = it },
        { bundledGeography(context.assets) })

    private fun show(tag: String) = compose.onNodeWithTag(tag).performScrollTo()

    private fun awaitTag(tag: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun result(text: Int) = show("posting.result").assertTextContains(context.getString(text))

    @Test fun composeARequestAndAnOfferThenRestoreAndDeleteTheDraft() {
        var current by mutableStateOf(model())
        val times = ArrayDeque(listOf("2026-12-24T11:00", "2026-12-24T09:00"))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    key(current) {
                        PostingPanel(current.state, current::edit, { current.check() }, { current.publish() },
                            current::answerOffered, current::delete) { _, picked ->
                            picked(times.removeFirst())
                        }
                    }
                }
            }
        }
        awaitTag("posting.publish")
        compose.onNodeWithTag("posting.restored").assertDoesNotExist()
        show("posting.check").performClick()
        result(R.string.posting_issue_title)
        result(R.string.posting_issue_description)
        result(R.string.posting_issue_location)

        show("posting.zip").performTextInput("60601")
        show("posting.field.title").performTextInput("Fictional soup")
        show("posting.field.description").performTextInput(canary)
        show("posting.urgency").performClick()
        compose.onNodeWithTag("posting.urgency.5").performClick()
        show("posting.start").performClick()
        show("posting.end").performClick()
        show("posting.check").performClick()
        result(R.string.posting_issue_time)
        show("posting.end.clear").performClick()
        show("posting.check").performClick()
        result(R.string.posting_nothing_missing)

        show("posting.offer").performClick()
        compose.onNodeWithTag("posting.urgency").assertDoesNotExist()
        compose.runOnIdle { current.save() }
        compose.waitUntil(10_000) { modelStore.load(did)?.offer == true }

        compose.runOnIdle { current = model() }
        awaitTag("posting.restored")
        show("posting.offer").assertIsSelected()
        show("posting.field.title").assertTextContains("Fictional soup")
        show("posting.field.description").assertTextContains(canary)

        show("posting.delete").performClick()
        show("posting.delete").assertIsNotEnabled()
        show("posting.request").assertIsSelected()
        compose.onNodeWithTag("posting.restored").assertDoesNotExist()
        compose.waitUntil(10_000) { !path.exists() }
    }

    @Test fun publishingWithoutAnAnswerKeepsTheDraftAndSaysSoAfterARestart() {
        val draft = PostingDraft(title = "Fictional soup", description = canary, postalCode = "60601")
        store().save(did, draft)
        var current by mutableStateOf(model())
        var shown by mutableStateOf<PostingState?>(null)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    key(current) {
                        PostingPanel(shown ?: current.state, current::edit, { current.check() }, { current.publish() },
                            current::answerOffered, current::delete) { _, _ -> }
                    }
                }
            }
        }
        awaitTag("posting.publish")
        compose.onNodeWithTag("posting.unconfirmed").assertDoesNotExist()
        show("posting.publish").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("posting.unconfirmed").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("posting.published").assertDoesNotExist()
        val attempt = current.state.attempt
        assertNotNull(attempt)
        assertEquals(draft, store().load(did))

        compose.runOnIdle { current = model() }
        awaitTag("posting.unconfirmed")
        assertEquals(attempt, current.state.attempt)
        show("posting.field.title").assertTextContains("Fictional soup")

        // The server's refusals are next to what they are about.
        for (place in RefusalPlace.entries) {
            compose.runOnIdle { shown = PostingState(draft, refusal = PostRefusal(place, R.string.posting_refused_private)) }
            show("posting.refusal").assertTextEquals(context.getString(R.string.posting_refused_private))
        }
        compose.runOnIdle { shown = PostingState(draft, publishing = true, attempt = attempt) }
        for (control in listOf("publish", "check", "delete", "zip", "field.title")) show("posting.$control").assertIsNotEnabled()
        compose.onNodeWithTag("posting.unconfirmed").assertDoesNotExist()
        compose.runOnIdle { shown = PostingState(published = true) }
        show("posting.published").assertIsDisplayed()
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        val draft = PostingDraft(title = "Sopa ficticia", postalCode = "10111", startAt = "2026-12-24T09:00")
        store().save(did, draft)
        val model = model()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) {
                            PostingPanel(model.state, model::edit, { model.check() }, { model.publish() }, model::answerOffered,
                                model::delete) { _, _ -> }
                        }
                    }
                }
            }
        }
        awaitTag("posting.county")
        compose.runOnIdle { model.start(PostingDraft(title = "Otra solicitud ficticia")) }
        show("posting.check").performClick()
        listOf("posting.offered", "posting.keepDraft", "posting.replaceDraft","posting.request", "posting.offer", "posting.zip", "posting.county", "posting.field.title",
            "posting.field.description", "posting.category", "posting.urgency", "posting.tags", "posting.start",
            "posting.start.clear", "posting.end", "posting.result", "posting.check", "posting.publish", "posting.delete")
            .forEach { show(it).assertIsDisplayed() }
    }
}
