package org.example.patchwork.shell.chat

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
import org.example.patchwork.shell.posting.refused

/** How often the open conversation reads again, and how many times before it waits for the member. */
const val CHAT_REFRESH_SECONDS = 10
const val CHAT_REFRESH_LIMIT = 60
/** A refresh reads as many messages as are on screen, up to this many, so removals show there too. */
const val CHAT_REFRESH_SIZE = 60
/** How long a message is on screen before it counts as read. The server allows 30 changes a minute. */
private const val READ_SECONDS = 2

/** Text on its way to the server. [key] stays with it until the server says what became of it. */
class Outgoing(val text: String = "", val key: String? = null, val sending: Boolean = false,
    val unconfirmed: Boolean = false) {
    val length = text.trim().length
    val sendable = !sending && length in 1..MESSAGE_LIMIT
    override fun toString() = "Outgoing(redacted)"
}

/** Something to say about the message [about], or about sending when that is null. */
class Notice(@StringRes val text: Int, val about: String? = null)

/** Where the screen should move to: a message, or the end of the conversation when [message] is null. */
class Move(val message: String?)

/** In [Notice.about], for the button that loads older messages. */
const val OLDER = "older"

/**
 * [messages] is missing until the server has sent it and after access was lost. [older] is the server's
 * cursor. [arrived] counts what others sent while the conversation was open. [handles] has the verified
 * handles of the people in it by account.
 */
data class ChatState(
    val target: ChatTarget? = null, val conversation: Conversation? = null,
    val handles: Map<String, String> = emptyMap(),
    val messages: List<Message>? = null, val older: Long? = null, val arrived: Int = 0,
    val outgoing: Outgoing = Outgoing(), val move: Move? = null,
    val loading: Boolean = false, val busy: Boolean = false, val stale: Boolean = false, val paused: Boolean = false,
    @StringRes val failure: Int? = null, val notice: Notice? = null) {
    override fun toString() = "ChatState(redacted)"
}

interface ChatActions {
    fun close()
    fun reload()
    fun older()
    fun write(text: String)
    fun send()
    fun remove(message: Message)
    fun report(message: Message)
    /** The whole end of [message] is in front of the member. */
    fun shown(message: Message)
    fun moved()
}

/**
 * One open conversation at a time. Messages are held here only while their screen is up. Text that was not
 * sent stays until the server accepts it or closes the conversation, or this member signs out.
 */
class ChatViewModel(
    private val api: ChatApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend () -> Unit = { delay(CHAT_REFRESH_SECONDS * 1000L) },
    private val settle: suspend () -> Unit = { delay(READ_SECONDS * 1000L) }
) : ViewModel(scope), ChatActions {
    var state by mutableStateOf(ChatState())
        private set
    private class Draft(val conversation: Conversation, val outgoing: Outgoing)
    private val drafts = mutableMapOf<String, Draft>()
    // The server applies a key once, so a retry of the same change repeats its key.
    private val keys = mutableMapOf<String, String>()
    private val seen = mutableSetOf<String>()
    // Accounts whose handle the server has already been asked for.
    private val named = mutableSetOf<String>()
    private var readThrough = 0L
    private var front = false
    private var watching: Job? = null
    private var marking: Job? = null
    // Only the answer to the newest read is shown.
    private var asked = 0
    private var sentHere = false

    /** Chooses the conversation. Its screen starts the reading. */
    fun open(target: ChatTarget) {
        close()
        state = ChatState(target)
    }

    override fun close() {
        forget()
        state = ChatState()
    }

    private fun forget() {
        rest()
        asked++
        seen.clear()
        named.clear()
        readThrough = 0
        sentHere = false
    }

    /** Reads now and then every [CHAT_REFRESH_SECONDS] seconds, [CHAT_REFRESH_LIMIT] times, until [rest]. */
    fun watch() {
        if (state.target == null) return
        watching?.cancel()
        front = true
        state = state.copy(paused = false)
        watching = viewModelScope.launch {
            read()
            repeat(CHAT_REFRESH_LIMIT) {
                pause()
                read()
            }
            state = state.copy(paused = true)
        }
    }

    /** The conversation is out of sight, so nothing more is read for it or marked as read. */
    fun rest() {
        front = false
        watching?.cancel()
        marking?.cancel()
        state = state.copy(loading = false)
    }

    override fun reload() {
        state = state.copy(notice = null)
        watch()
    }

    override fun moved() { state = state.copy(move = null) }

    private suspend fun read() {
        val target = state.target ?: return
        val ticket = ++asked
        state = state.copy(loading = state.messages == null)
        try {
            var conversation = state.conversation
            if (conversation == null) {
                val opened = withContext(io) { api.open(target, UUID.randomUUID().toString()) }
                if (ticket != asked) return
                readThrough = opened.readThrough
                conversation = opened
                state = state.copy(conversation = opened, outgoing = drafts[opened.id]?.outgoing ?: Outgoing())
                // The title of a direct conversation is the other person's name.
                name(opened)
                if (ticket != asked) return
            }
            val size = (state.messages?.size ?: 0).coerceIn(PAGE_SIZE, CHAT_REFRESH_SIZE)
            val page = withContext(io) { api.messages(conversation.id, size) }
            if (ticket != asked) return
            show(page)
            name(conversation, page.messages)
        } catch (failure: MemberFailure) {
            if (ticket == asked) unreadable(failure)
        }
    }

    /** Finds the handles of the other person and of who wrote [messages]. Without them the screen shows a short account ID. */
    private suspend fun name(conversation: Conversation, messages: List<Message> = emptyList()) {
        val authors = messages.filter { !it.own }.mapNotNull { it.author }
        val unnamed = (listOfNotNull(conversation.counterpart) + authors).distinct() - named
        if (unnamed.isEmpty()) return
        val found = try { withContext(io) { api.handles(unnamed) } } catch (_: MemberFailure) { return }
        if (state.conversation !== conversation) return
        named += unnamed
        state = state.copy(handles = state.handles + found)
    }

    private fun show(page: Page) {
        val before = state.messages
        val newest = before?.lastOrNull()?.sequence ?: 0
        val first = page.messages.firstOrNull()?.sequence
        // Older messages stay only when nothing can be missing between them and this page.
        val kept = if (page.next == null || first == null || first > newest) emptyList()
            else before.orEmpty().filter { it.sequence < first }
        val move = when {
            before == null -> Move(page.messages.find { !it.own && it.sequence > readThrough }?.id)
            sentHere -> Move(null)
            else -> state.move
        }
        sentHere = false
        state = state.copy(messages = kept + page.messages, older = if (kept.isEmpty()) page.next else state.older,
            arrived = state.arrived + if (before == null) 0 else page.messages.count { !it.own && it.sequence > newest },
            move = move, loading = false, stale = false, failure = null)
        markSeen()
    }

    private fun unreadable(failure: MemberFailure) {
        when {
            failure.status in 400..499 && failure.status != 429 -> lose(failure)
            // The server did not say anything about access, so what is on screen stays, marked as old.
            state.messages != null && failure.code != "INVALID_RESPONSE" -> state = state.copy(loading = false, stale = true)
            else -> state = state.copy(messages = null, older = null, loading = false, notice = null,
                failure = memberFailureText(failure.code))
        }
    }

    /** The conversation is closed to this member. Nothing of it stays, and the reason does not say who did what. */
    private fun lose(failure: MemberFailure) {
        val target = state.target
        val open = state.conversation?.id
        drafts.values.removeAll { it.conversation.id == open || it.conversation.isAt(target) }
        forget()
        val known = memberFailureText(failure.code)
        state = ChatState(target, failure = if (known == R.string.member_failed) R.string.chat_unavailable else known)
    }

    /** After a change to [conversation] failed: whether that was because it is closed to this member. */
    private fun lost(conversation: Conversation, failure: MemberFailure): Boolean {
        val gone = failure.status in setOf(401, 403) ||
            failure.status in setOf(404, 409) && failure.code !in aboutOneMessage &&
                // The second is what the server says about a conversation on a request to join.
                (failure.code.startsWith("CHAT_") || failure.code == "GROUP_NOT_FOUND")
        if (gone) {
            drafts.remove(conversation.id)
            if (state.conversation?.id == conversation.id) lose(failure)
        }
        return gone
    }

    override fun older() {
        val conversation = state.conversation ?: return
        val cursor = state.older ?: return
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch {
            val page = try { withContext(io) { api.messages(conversation.id, PAGE_SIZE, cursor) } } catch (failure: MemberFailure) {
                if (state.conversation !== conversation) return@launch
                if (failure.status in 400..499 && failure.status != 429) lose(failure)
                else state = state.copy(busy = false, notice = Notice(R.string.chat_older_failed, OLDER))
                return@launch
            }
            if (state.conversation !== conversation) return@launch
            val shown = state.messages
            // A refresh may have replaced the list these belong to.
            state = if (shown == null || state.older != cursor) state.copy(busy = false)
                else state.copy(messages = page.messages + shown, older = page.next, busy = false,
                    move = shown.firstOrNull()?.let { Move(it.id) })
            markSeen()
            name(conversation, page.messages)
        }
    }

    override fun write(text: String) {
        val conversation = state.conversation ?: return
        val now = state.outgoing
        if (now.sending) return
        // The key stays: a try without an answer may have arrived, and the server then refuses the changed text.
        keep(conversation, Outgoing(text, now.key, unconfirmed = now.unconfirmed))
        if (state.notice != null && state.notice?.about == null) state = state.copy(notice = null)
    }

    private fun keep(conversation: Conversation, outgoing: Outgoing) {
        if (outgoing.text.isEmpty() && outgoing.key == null) drafts.remove(conversation.id)
        else drafts[conversation.id] = Draft(conversation, outgoing)
        if (state.conversation?.id == conversation.id) state = state.copy(outgoing = outgoing)
    }

    override fun send() {
        val conversation = state.conversation ?: return
        val now = state.outgoing
        if (!now.sendable) return
        val key = now.key ?: UUID.randomUUID().toString()
        state = state.copy(notice = null)
        keep(conversation, Outgoing(now.text, key, sending = true, unconfirmed = now.unconfirmed))
        viewModelScope.launch {
            val failure = try {
                withContext(io) { api.send(conversation.id, now.text.trim(), key) }
                null
            } catch (problem: MemberFailure) { problem }
            // Access was lost in the meantime, and the text went with it.
            if (drafts[conversation.id]?.outgoing?.key != key) return@launch
            if (failure != null && lost(conversation, failure)) return@launch
            val earlier = failure?.code == "IDEMPOTENCY_KEY_REUSED"
            // The chat's own refusals come after the check for an earlier try, so that one did not arrive either.
            val settled = failure != null && (earlier || failure.code.startsWith("CHAT_") || failure.code == "INVALID_CHAT_MESSAGE" ||
                failure.refused && !now.unconfirmed)
            val notice = when {
                failure == null -> R.string.chat_sent
                earlier -> R.string.chat_sent_earlier
                settled -> chatRefusalText(failure.code)
                else -> null
            }
            keep(conversation, when {
                failure == null -> Outgoing()
                settled -> Outgoing(now.text)
                else -> Outgoing(now.text, key, unconfirmed = true)
            })
            if (state.conversation?.id != conversation.id) return@launch
            state = state.copy(notice = notice?.let { Notice(it) })
            if (failure == null || earlier) {
                sentHere = true
                if (front) watch()
            }
        }
    }

    override fun remove(message: Message) = change("remove", message, R.string.chat_removed) { conversation, key ->
        api.remove(conversation.id, message.id, key)
    }

    override fun report(message: Message) = change("report", message, R.string.chat_reported) { conversation, key ->
        api.report(conversation.id, message.id, key)
        null
    }

    /** [request] answers what the message has become, or null when it stays as it is. */
    private fun change(name: String, message: Message, @StringRes done: Int, request: (Conversation, String) -> Message?) {
        val conversation = state.conversation ?: return
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        val key = keys.getOrPut("$name:${message.id}") { UUID.randomUUID().toString() }
        viewModelScope.launch {
            var failure: MemberFailure? = null
            val changed = try { withContext(io) { request(conversation, key) } } catch (problem: MemberFailure) {
                failure = problem
                null
            }
            if (failure?.refused != false) keys.remove("$name:${message.id}")
            if (failure != null && lost(conversation, failure)) return@launch
            if (state.conversation !== conversation) return@launch
            // A read already under way would show the message from before.
            if (changed != null) asked++
            val text = failure?.let { if (it.refused) chatRefusalText(it.code) else R.string.chat_change_unconfirmed } ?: done
            state = state.copy(busy = false, notice = Notice(text, message.id),
                messages = state.messages?.map { if (it.id == changed?.id) changed else it })
        }
    }

    override fun shown(message: Message) {
        if (seen.add(message.id)) markSeen()
    }

    /**
     * The newest message the member has read. The server marks everything before it too, so it is the last
     * one without an unseen message before it, and there is none while unread messages may not be loaded.
     */
    private fun lastSeen(): Message? {
        val messages = state.messages ?: return null
        if (state.older != null && messages.none { it.sequence <= readThrough }) return null
        return messages.filter { !it.own && it.sequence > readThrough }.takeWhile { it.id in seen }.lastOrNull()
    }

    private fun markSeen() {
        val conversation = state.conversation ?: return
        if (!front || marking?.isActive == true || lastSeen() == null) return
        marking = viewModelScope.launch {
            while (true) {
                settle()
                val message = lastSeen() ?: break
                try { withContext(io) { api.markRead(conversation.id, message.id, UUID.randomUUID().toString()) } } catch (failure: MemberFailure) {
                    // The next refresh tries again.
                    lost(conversation, failure)
                    break
                }
                readThrough = message.sequence
            }
        }
    }
}

/** Refusals that say something about one message or one try, not about the conversation. */
private val aboutOneMessage = setOf("CHAT_RATE_LIMITED", "CHAT_DUPLICATE_UNAVAILABLE", "CHAT_MESSAGE_NOT_FOUND",
    "CHAT_MESSAGE_NOT_REDACTABLE", "CHAT_MESSAGE_NOT_REPORTABLE")

/** Why the server said no. Nothing was changed. */
@StringRes
internal fun chatRefusalText(code: String): Int = when (code) {
    "CHAT_RATE_LIMITED" -> R.string.chat_refused_limit
    "RATE_LIMITED" -> R.string.chat_refused_busy
    "INVALID_CHAT_MESSAGE" -> R.string.chat_refused_invalid
    "CHAT_MESSAGE_NOT_REDACTABLE" -> R.string.chat_refused_remove
    "CHAT_MESSAGE_NOT_REPORTABLE" -> R.string.chat_refused_report
    else -> memberFailureText(code)
}
