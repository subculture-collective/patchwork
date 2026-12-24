package org.example.patchwork.shell.notifications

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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.Arrival
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.links.notificationTarget
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

data class NotificationsState(
    val filter: NotificationFilter = NotificationFilter.ACTIVE,
    /** Null until the first answer for this filter. */
    val items: List<MemberNotification>? = null,
    /** Null until the server has said it. */
    val unread: Int? = null,
    val total: Int = 0,
    val next: String? = null,
    val busy: Boolean = false,
    @StringRes val failure: Int? = null,
    @StringRes val notice: Int? = null,
    /** A page of the website that a tapped notification leads to and this app does not have. */
    val website: String? = null
) {
    // What is in it is private.
    override fun toString() = "NotificationsState(redacted)"
}

interface NotificationsActions {
    fun reload()
    fun filter(filter: NotificationFilter)
    fun more()
    fun mark(item: MemberNotification, read: Boolean)
    fun markAllRead()
    fun archive(item: MemberNotification)
    fun open(item: MemberNotification)
}

/** The member's notifications and their unread count. It lives with the signed-in member. */
class NotificationsViewModel(
    private val api: NotificationsApi,
    private val did: String,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), NotificationsActions {
    var state by mutableStateOf(NotificationsState())
        private set
    /** Where the shell should go next. It takes this once. */
    var target by mutableStateOf<Arrival?>(null)

    // One key for each change until it succeeds. The change itself is in the name.
    private val keys = mutableMapOf<String, String>()

    override fun reload() = work { refresh() }

    override fun filter(filter: NotificationFilter) {
        if (state.busy) return
        state = state.copy(filter = filter, items = null, next = null)
        reload()
    }

    override fun more() = work {
        val page = withContext(io) { api.list(state.filter, state.next) }
        // Something can have moved between two pages while they were read.
        val known = state.items.orEmpty()
        show(page, known + page.items.filter { new -> known.none { it.id == new.id } })
    }

    override fun mark(item: MemberNotification, read: Boolean) =
        change("mark:${item.id}:$read", if (read) R.string.notifications_marked_read else R.string.notifications_marked_unread) {
            api.mark(item.id, read, it)
        }
    override fun markAllRead() = change("readAll", R.string.notifications_marked_all) { api.markAllRead(it) }
    override fun archive(item: MemberNotification) =
        change("archive:${item.id}", R.string.notifications_archived) { api.archive(item.id, it) }

    /** Opens what a notification in the list is about, and marks it read. */
    override fun open(item: MemberNotification) = work { go(item) }

    /**
     * The person tapped a notification of the phone. The tap says only which one, so its screen comes from the
     * member's own list. [owner] is whose notification it was, when the phone knows.
     */
    fun tapped(id: String, owner: String?) = work {
        val found = if (owner != null && owner != did) null else withContext(io) { api.find(id) }
        if (found != null) go(found)
        refresh()
        if (found == null) state = state.copy(notice =
            if (owner != null && owner != did) R.string.notifications_other_account else R.string.notifications_gone)
    }

    /** Only the number, for the Account tab. A failure keeps the last one, since nobody asked. */
    fun count() {
        viewModelScope.launch {
            val page = try { withContext(io) { api.list(NotificationFilter.UNREAD, limit = 1) } } catch (_: MemberFailure) { return@launch }
            state = state.copy(unread = page.unread)
        }
    }

    private suspend fun go(item: MemberNotification) {
        val path = item.path
        when (path?.let(::notificationTarget)) {
            LinkTarget.Notifications -> {}
            null, LinkTarget.Settings -> state = if (path == null) state.copy(notice = R.string.notifications_no_screen)
                else state.copy(notice = R.string.notifications_on_website, website = path)
            else -> target = Arrival(path, did = did)
        }
        if (item.read) return
        val key = keys.getOrPut("mark:${item.id}:true") { UUID.randomUUID().toString() }
        // The screen opens whether or not this works.
        try { withContext(io) { api.mark(item.id, true, key) } } catch (_: MemberFailure) { return }
        keys.clear()
        state = state.copy(unread = state.unread?.let { maxOf(0, it - 1) },
            items = state.items?.map { if (it.id == item.id) it.copy(read = true) else it })
    }

    private fun change(name: String, @StringRes done: Int, request: (String) -> Unit) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        val refusal = try {
            withContext(io) { request(key) }
            keys.clear()
            null
        } catch (failure: MemberFailure) { failure }
        // Whatever the server answered, its list is what counts.
        refresh()
        state = if (refusal == null) state.copy(notice = done) else state.copy(notice = failureText(refusal.code))
    }

    private suspend fun refresh() = show(withContext(io) { api.list(state.filter) }, null)

    private fun show(page: NotificationPage, items: List<MemberNotification>?) {
        state = state.copy(items = items ?: page.items, total = page.total, unread = page.unread, next = page.next)
    }

    /** Runs one thing at a time. What was shown stays when the server cannot be reached. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, failure = null, notice = null, website = null)
        viewModelScope.launch {
            try { block() } catch (failure: MemberFailure) {
                state = state.copy(failure = failureText(failure.code), items = state.items.takeIf { failure.code == "OFFLINE" })
            }
            state = state.copy(busy = false)
        }
    }

    @StringRes private fun failureText(code: String) = when (code) {
        "NOTIFICATION_NOT_FOUND" -> R.string.notifications_gone
        else -> memberFailureText(code)
    }
}
