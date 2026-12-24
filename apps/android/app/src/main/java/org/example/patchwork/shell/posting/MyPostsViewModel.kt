package org.example.patchwork.shell.posting

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PostalArea
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

/** [post] and [lifecycle] are missing until the server has sent both; nothing can be changed without them. */
data class OpenPost(val row: PostRow, val post: OwnPost? = null, val lifecycle: PostLifecycle? = null) {
    /** The server takes files only for a post that is still open. */
    val canAddFiles get() = post?.closed == false && lifecycle != null && lifecycle.status !in setOf("resolved", "archived")
}

/** Unsaved changes to a public post. They are only in memory. */
data class PostEdit(val draft: PostingDraft, val area: PostalArea? = null, val issues: List<PostingIssue> = emptyList(),
    val refusal: PostRefusal? = null)

data class MyPostsState(val list: PostPage? = null, val open: OpenPost? = null, val edit: PostEdit? = null,
    val busy: Boolean = false, @StringRes val loadFailure: Int? = null, @StringRes val notice: Int? = null)

interface MyPostsActions {
    fun reload()
    fun page(number: Int)
    fun open(row: PostRow?)
    fun startEdit()
    fun edit(draft: PostingDraft)
    fun cancelEdit()
    fun saveEdit()
    fun close()
    fun sync()
    fun delete()
}

class MyPostsViewModel(
    private val api: PostsApi,
    geography: () -> PublicGeography,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), MyPostsActions {
    var state by mutableStateOf(MyPostsState())
        private set
    private val geography = lazy(geography)
    private var page = 1

    // The server applies a key once and only for the same body, so a retry repeats the key and the time.
    private class Command(val key: String = UUID.randomUUID().toString(),
        val at: String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString())
    private val commands = mutableMapOf<String, Command>()

    override fun reload() = work { refresh() }
    override fun page(number: Int) { if (!state.busy) { page = number; reload() } }

    override fun open(row: PostRow?) {
        if (state.busy) return
        state = state.copy(open = row?.let { OpenPost(it) }, edit = null, loadFailure = null)
        reload()
    }

    override fun startEdit() {
        val post = state.open?.post ?: return
        val draft = post.draft ?: return
        if (state.busy || post.closed) return
        work {
            // The first look at the packaged areas reads a file.
            val area = withContext(io) { geography.value.postalArea(draft.postalCode) }
            state = state.copy(edit = PostEdit(draft, area))
        }
    }

    override fun edit(draft: PostingDraft) {
        if (state.busy || state.edit == null) return
        state = state.copy(edit = PostEdit(draft, geography.value.postalArea(draft.postalCode)))
    }

    /** Reads the post again: an earlier try to save may have gone through. */
    override fun cancelEdit() {
        if (state.busy) return
        state = state.copy(edit = null)
        reload()
    }

    override fun saveEdit() {
        val post = state.open?.post ?: return
        val edit = state.edit ?: return
        // A post that shows a county has no ZIP to fill in. Leaving the ZIP empty keeps that county.
        val kept = post.countyId.takeIf { edit.draft.postalCode.isEmpty() }
        val (issues, changed) = if (kept == null) edit.draft.check(edit.area, ZoneOffset.UTC)
            else edit.draft.copy(countyInstead = true).check(PostalArea("", "", true, kept), ZoneOffset.UTC)
        state = state.copy(edit = edit.copy(issues = issues, refusal = null))
        if (changed == null) return
        work {
            val failure = send("edit:${post.uri}:${post.cid}:${changed.digest()}") { api.update(post, changed, it.at, it.key) }
            when {
                failure == null -> { state = state.copy(edit = null, notice = R.string.posts_saved); refresh() }
                // The form stays, so pressing save again repeats the same change.
                !failure.refused -> state = state.copy(notice = R.string.posts_unconfirmed)
                failure.status == 422 || failure.code in setOf("SUBMISSION_SAFETY_UNAVAILABLE", "POSTAL_CODE_REQUIRED",
                    "INVALID_COMMAND", "INVALID_RECORD", "MAINTENANCE_MODE_ACTIVE") ->
                    state = state.copy(edit = state.edit?.copy(refusal = postRefusal(failure)))
                else -> { state = state.copy(edit = null, notice = changeFailureText(failure.code)); refresh() }
            }
        }
    }

    override fun close() {
        val post = state.open?.post ?: return
        if (state.open?.lifecycle?.canClose(post) != true) return
        work {
            val failure = send("close:${post.uri}") { api.close(post.uri, it.at, it.key) }
            if (failure == null) updatePublicCopy(post, R.string.posts_closed) else failed(failure)
            refresh()
        }
    }

    override fun sync() {
        val post = state.open?.post ?: return
        if (state.open?.lifecycle?.needsSync(post) != true) return
        work { updatePublicCopy(post, R.string.posts_saved); refresh() }
    }

    override fun delete() {
        val post = state.open?.post ?: return
        work {
            val failure = send("delete:${post.uri}:${post.cid}") { api.delete(post, it.key) }
            if (failure == null) state = state.copy(open = null, edit = null, notice = R.string.posts_deleted)
            else failed(failure)
            refresh()
        }
    }

    private suspend fun updatePublicCopy(post: OwnPost, @StringRes done: Int) {
        val failure = send("sync:${post.uri}:${post.cid}") { api.sync(post, it.at, it.key) }
        state = state.copy(notice = when {
            failure == null -> done
            failure.code == "REVISION_CONFLICT" -> R.string.posts_changed_elsewhere
            else -> R.string.posts_public_pending
        })
    }

    private fun failed(failure: MemberFailure) {
        state = state.copy(notice = if (failure.refused) changeFailureText(failure.code) else R.string.posts_unconfirmed)
    }

    /** Null when the server confirmed the change. The key is forgotten once the server has answered for it. */
    private suspend fun send(name: String, request: (Command) -> Unit): MemberFailure? {
        val command = commands.getOrPut(name) { Command() }
        return try {
            withContext(io) { request(command) }
            commands.remove(name)
            null
        } catch (failure: MemberFailure) {
            if (failure.refused) commands.remove(name)
            failure
        }
    }

    /** Runs one thing at a time. Signing out cancels it before its next request. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch {
            block()
            state = state.copy(busy = false)
        }
    }

    private suspend fun refresh() {
        val open = state.open
        try {
            if (open == null) {
                state = state.copy(list = withContext(io) { api.mine(page) }, loadFailure = null)
                return
            }
            val row = withContext(io) { api.row(open.row.uri) }
            if (row == null) {
                state = state.copy(open = null, edit = null, notice = R.string.posts_gone,
                    list = state.list?.let { list -> list.copy(rows = list.rows.filterNot { it.uri == open.row.uri }) })
                return
            }
            state = state.copy(open = OpenPost(row))
            val loaded = withContext(io) { OpenPost(row, api.read(row.uri), api.lifecycle(row.uri)) }
            state = state.copy(open = loaded, loadFailure = null)
        } catch (failure: MemberFailure) {
            // What was shown may be out of date, so nothing on it can be changed until it loads again.
            state = state.copy(open = state.open?.copy(post = null, lifecycle = null), edit = null,
                loadFailure = memberFailureText(failure.code))
        }
    }
}

@StringRes
private fun changeFailureText(code: String): Int = when (code) {
    "REVISION_CONFLICT", "NOT_FOUND" -> R.string.posts_changed_elsewhere
    "TRANSITION_NOT_ALLOWED", "ROLE_NOT_PERMITTED" -> R.string.posts_cannot_close
    "PICKUP_HAS_ACTIVE_HELPERS" -> R.string.posts_active_helpers
    "UNAUTHORIZED", "FORBIDDEN", "PICKUP_FORBIDDEN" -> R.string.posts_forbidden
    else -> memberFailureText(code)
}
