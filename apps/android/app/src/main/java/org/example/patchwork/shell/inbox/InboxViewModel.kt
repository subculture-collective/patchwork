package org.example.patchwork.shell.inbox

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.offers.AidPost
import org.example.patchwork.shell.offers.OffersApi
import org.example.patchwork.shell.offers.offersRefusalText
import org.example.patchwork.shell.posting.refused

/** How often the open screen reads again, and how many times before it waits for the member. */
const val REFRESH_SECONDS = 30
const val REFRESH_LIMIT = 20

/**
 * [data] is missing until the server has sent it and after it could not be read again. [open] is the
 * accepted connection on screen, or null for the lists.
 */
data class InboxState(
    val data: Inbox? = null, val unreadOnly: Boolean = false, val open: String? = null, val post: AidPost? = null,
    val loading: Boolean = false, val busy: Boolean = false, val paused: Boolean = false,
    @StringRes val loadFailure: Int? = null, @StringRes val notice: Int? = null) {
    override fun toString() = "InboxState(redacted)"
}

interface InboxActions {
    fun reload()
    fun unreadOnly(value: Boolean)
    fun open(id: String?)
    fun markRead(entry: Entry)
    fun change(connection: Connection, step: Step)
}

class InboxViewModel(
    private val api: InboxApi,
    private val posts: OffersApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend () -> Unit = { delay(REFRESH_SECONDS * 1000L) }
) : ViewModel(scope), InboxActions {
    var state by mutableStateOf(InboxState())
        private set
    // The server applies a key once, so a retry of the same change repeats its key.
    private val keys = mutableMapOf<String, String>()
    private var watching: Job? = null
    // Only the answer to the newest read is shown.
    private var asked = 0

    /** Reads now and then every [REFRESH_SECONDS] seconds, [REFRESH_LIMIT] times, until [rest]. */
    fun watch() {
        watching?.cancel()
        state = state.copy(paused = false)
        watching = viewModelScope.launch {
            // A change reads for itself when it is done.
            if (!state.busy) read()
            repeat(REFRESH_LIMIT) {
                pause()
                if (!state.busy) read()
            }
            state = state.copy(paused = true)
        }
    }

    /** The screen is out of sight, so nothing more is read for it. */
    fun rest() {
        watching?.cancel()
        state = state.copy(loading = false)
    }

    override fun reload() {
        state = state.copy(notice = null)
        watch()
    }

    override fun unreadOnly(value: Boolean) {
        if (state.busy) return
        // Entries from the other filter do not stay while the new ones are read.
        state = state.copy(unreadOnly = value, data = null, loadFailure = null, notice = null)
        watch()
    }

    override fun open(id: String?) {
        state = state.copy(open = id, post = null, notice = null)
        if (id != null) watch()
    }

    override fun markRead(entry: Entry) = change("read:${entry.id}", R.string.inbox_marked_read,
        check = { true },
        request = { api.markRead(entry.id, it) },
        landed = { data -> data.entries.none { it.id == entry.id && it.unread } })

    override fun change(connection: Connection, step: Step) {
        if (state.data?.arrangement(connection.id)?.active != true) return
        change("${step.wire}:${connection.id}",
            if (step == Step.COMPLETE) R.string.inbox_completed else R.string.inbox_cancelled,
            // What is on screen may be old, so the server is asked first.
            check = { api.connections().all.any { it.id == connection.id && it.active } },
            request = { api.change(connection.id, step, it) },
            landed = { it.arrangement(connection.id)?.status == step.status })
    }

    /**
     * Makes a change if [check] still allows it, reads everything again and says what happened. [landed] looks at
     * the server's answer, because the answer to a change can get lost on the way.
     */
    private fun change(name: String, @StringRes done: Int, check: () -> Boolean, request: (String) -> Unit,
        landed: (Inbox) -> Boolean) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        // A read already under way would show the state from before.
        asked++
        viewModelScope.launch {
            var unchecked: MemberFailure? = null
            var failure: MemberFailure? = null
            val allowed = try { withContext(io) { check() } } catch (problem: MemberFailure) {
                unchecked = problem
                false
            }
            if (allowed) {
                val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
                try { withContext(io) { request(key) } } catch (problem: MemberFailure) { failure = problem }
                if (failure?.refused != false) keys.remove(name)
            }
            read()
            val data = state.data
            val refusal = failure?.takeIf { it.refused }
            val notice = when {
                unchecked != null -> memberFailureText(unchecked.code)
                refusal != null -> inboxRefusalText(refusal.code)
                data == null -> if (failure != null) R.string.offers_unconfirmed else if (allowed) done else null
                landed(data) -> { keys.remove(name); done }
                failure != null -> R.string.offers_unconfirmed
                else -> R.string.offers_changed
            }
            state = state.copy(notice = notice, busy = false)
        }
    }

    private suspend fun read() {
        val ticket = ++asked
        val unreadOnly = state.unreadOnly
        val open = state.open
        state = state.copy(loading = state.data == null && state.loadFailure == null)
        try {
            // Separate steps, so signing out stops the requests that have not left yet.
            val connections = withContext(io) { api.connections() }
            val (entries, unread) = withContext(io) { api.entries(unreadOnly) }
            // Names and titles are a convenience: without them the lists still work.
            val handles = withContext(io) {
                try { api.handles(connections.all.map { it.counterpart }) } catch (_: MemberFailure) { emptyMap() }
            }
            val post = connections.all.find { it.id == open }?.let {
                withContext(io) { try { posts.post(it.uri) } catch (_: MemberFailure) { null } }
            }
            if (ticket != asked) return
            state = state.copy(data = Inbox(entries, unread, connections, handles), post = post, loading = false,
                loadFailure = null)
        } catch (failure: MemberFailure) {
            if (ticket != asked) return
            // What was shown may no longer be this member's to see.
            state = state.copy(data = null, post = null, loading = false, loadFailure = memberFailureText(failure.code))
        }
    }
}

/** Why the server said no. Nothing was changed. */
@StringRes
internal fun inboxRefusalText(code: String): Int = when (code) {
    "CONNECTION_NOT_ACTIVE" -> R.string.inbox_refused_not_active
    "CONNECTION_EXPIRED" -> R.string.inbox_refused_expired
    "CONNECTION_NOT_FOUND" -> R.string.inbox_gone
    "CONNECTION_FORBIDDEN" -> R.string.offers_refused_forbidden
    "INBOX_ITEM_NOT_FOUND" -> R.string.inbox_refused_entry
    else -> offersRefusalText(code)
}
