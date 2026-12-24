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
import org.example.patchwork.shell.posting.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The member's own posts, from the responses the server's tests check. */
class PostsJourneyTest {
    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun fixture(name: String) = JSONObject(instrumentation.context.assets.open("$name.json")
        .bufferedReader().use { it.readText() })
    private fun post(change: JSONObject.() -> Unit = {}) = fixture("authoring-post").let {
        OwnPost(it.getString("uri"), it.getString("cid"), it.getJSONObject("record").apply(change))
    }
    private val row = post().let { PostRow(it.uri, it.title, false, "open", "projected") }
    private val lifecycle = fixture("post-lifecycle").let { json ->
        val next = json.getJSONArray("validTransitions")
        PostLifecycle(json.getString("currentStatus"), List(next.length()) { next.getString(it) }, json.getString("publicSyncState"))
    }
    private val opened = MyPostsState(open = OpenPost(row, post(), lifecycle))

    private val done = mutableListOf<String>()
    private val actions = object : MyPostsActions {
        override fun reload() { done += "reload" }
        override fun page(number: Int) { done += "page $number" }
        override fun open(row: PostRow?) { done += "open ${row?.title}" }
        override fun startEdit() { done += "startEdit" }
        override fun edit(draft: PostingDraft) { done += "edit" }
        override fun cancelEdit() { done += "cancelEdit" }
        override fun saveEdit() { done += "saveEdit" }
        override fun close() { done += "close" }
        override fun sync() { done += "sync" }
        override fun delete() { done += "delete" }
    }

    private var state by mutableStateOf(MyPostsState())
    private fun show() = compose.setContent {
        MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { MyPostsPanel(state, actions) { done += "review $it" } } }
    }
    private fun tag(name: String) = compose.onNodeWithTag("posts.$name")
    private fun press(name: String) = tag(name).performScrollTo().performClick()
    private fun now(next: MyPostsState) = compose.runOnIdle { state = next }

    @Test fun loadingEmptyErrorAndPagesAreDistinct() {
        state = MyPostsState(busy = true)
        show()
        tag("loading").assertExists()
        tag("empty").assertDoesNotExist()
        tag("refresh").assertIsNotEnabled()
        now(MyPostsState(loadFailure = R.string.member_offline))
        tag("error").assertExists()
        tag("empty").assertDoesNotExist()
        press("refresh")
        now(MyPostsState(PostPage(emptyList(), 1, false)))
        tag("empty").assertExists()
        now(MyPostsState(PostPage(listOf(row), 2, true)))
        press("previous")
        press("next")
        press("row")
        assertEquals(listOf("reload", "page 1", "page 3", "open ${row.title}"), done)
    }

    @Test fun editCloseAndDeleteEachTakeTheirOwnPress() {
        state = opened
        show()
        press("review")
        assertEquals(listOf("review ${row.uri}"), done)
        done.clear()
        press("edit")
        press("close")
        press("delete")
        tag("delete.cancel").performClick()
        tag("delete.confirm").assertDoesNotExist()
        assertEquals(listOf("startEdit", "close"), done)
        press("delete")
        tag("delete.confirm").performClick()
        assertEquals("delete", done.last())
        now(opened.copy(busy = true))
        for (name in listOf("edit", "close", "delete", "back", "refresh")) tag(name).performScrollTo().assertIsNotEnabled()
    }

    @Test fun anEditKeepsItsTextWhenItIsRefusedOrUnconfirmed() {
        val edit = PostEdit(post().draft!!.copy(title = "Fictional change"))
        state = opened.copy(edit = edit, notice = R.string.posts_unconfirmed)
        show()
        tag("notice").assertExists()
        tag("county").performScrollTo().assertTextContains(post().area, substring = true)
        now(opened.copy(edit = edit.copy(refusal = PostRefusal(RefusalPlace.TEXT, R.string.posting_refused_private))))
        compose.onNodeWithTag("posting.refusal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("posting.field.title").performScrollTo().assertTextContains("Fictional change")
        press("save")
        press("cancelEdit")
        assertEquals(listOf("saveEdit", "cancelEdit"), done)
    }

    @Test fun closedUnfinishedAndUnknownPostsOfferOnlyWhatIsPossible() {
        // Closed in Patchwork, but the public copy is still open.
        state = opened.copy(open = OpenPost(row, post(), lifecycle.copy(status = "resolved", syncState = "failed")))
        show()
        tag("close").assertDoesNotExist()
        press("sync")
        assertEquals(listOf("sync"), done)
        now(opened.copy(open = OpenPost(row, post { put("status", "resolved") }, lifecycle.copy(status = "resolved"))))
        for (name in listOf("sync", "edit", "close")) tag(name).assertDoesNotExist()
        tag("delete").assertExists()
        // Values a later server may send.
        now(opened.copy(open = OpenPost(row.copy(status = "future", publicationState = "future"),
            post { put("category", "future") }, PostLifecycle("future", emptyList(), "future"))))
        tag("editUnknown").assertExists()
        for (name in listOf("sync", "edit", "close")) tag(name).assertDoesNotExist()
        // Without the server's answer nothing can be changed.
        now(MyPostsState(open = OpenPost(row), loadFailure = R.string.member_offline))
        for (name in listOf("edit", "close", "delete")) tag(name).assertDoesNotExist()
        tag("refresh").assertIsEnabled()
    }

    @Test fun everyControlIsReachableWithLargeSpanishTextOnANarrowPhone() {
        val context = instrumentation.targetContext
        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("es"))
            fontScale = 2f
        }
        val spanish = context.createConfigurationContext(configuration)
        state = opened
        compose.setContent {
            CompositionLocalProvider(LocalContext provides spanish, LocalConfiguration provides configuration,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(320.dp).fillMaxHeight()) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp)) { MyPostsPanel(state, actions) }
                    }
                }
            }
        }
        for (name in listOf("back", "refresh", "edit", "close", "delete")) tag(name).performScrollTo().assertIsDisplayed()
        press("delete")
        tag("delete.confirm").assertIsDisplayed()
        tag("delete.cancel").assertIsDisplayed().performClick()
        now(opened.copy(edit = PostEdit(post().draft!!)))
        for (name in listOf("county", "save", "cancelEdit")) tag(name).performScrollTo().assertIsDisplayed()
    }
}
