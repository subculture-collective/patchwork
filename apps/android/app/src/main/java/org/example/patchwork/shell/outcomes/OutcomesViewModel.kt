package org.example.patchwork.shell.outcomes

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
import org.example.patchwork.shell.inbox.inboxRefusalText
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.posting.refused

/** Something to tell the member about one connection. */
data class Notice(val connectionId: String, @StringRes val text: Int)

/**
 * [records] is missing until the server has sent it and after it could not be read again. [drafts] are by
 * connection, and [sending] is the connection whose outcome is on its way.
 */
data class OutcomesState(
    val records: List<Feedback>? = null, val drafts: Map<String, Draft> = emptyMap(), val loading: Boolean = false,
    val sending: String? = null, @StringRes val loadFailure: Int? = null, val notice: Notice? = null) {
    fun record(connectionId: String) = records?.find { it.connectionId == connectionId }
    override fun toString() = "OutcomesState(redacted)"
}

interface OutcomeActions {
    fun reload()
    fun edit(connectionId: String, draft: Draft)
    fun send(connectionId: String)
}

/** Belongs to the signed-in member, so everything typed goes when they sign out or someone else signs in. */
class OutcomesViewModel(
    private val api: OutcomesApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), OutcomeActions {
    var state by mutableStateOf(OutcomesState())
        private set
    // What was sent without a clear answer, and the key it went with. The server applies a key once.
    private val unanswered = mutableMapOf<String, Pair<Draft, String>>()
    // Only the answer to the newest read is shown.
    private var asked = 0

    override fun reload() {
        // Sending reads for itself when it is done.
        if (state.sending == null) viewModelScope.launch { read() }
    }

    override fun edit(connectionId: String, draft: Draft) {
        if (state.sending == null) state = state.copy(drafts = state.drafts + (connectionId to draft), notice = null)
    }

    override fun send(connectionId: String) {
        if (state.sending != null || state.records == null || state.record(connectionId) != null) return
        val draft = state.drafts[connectionId] ?: Draft()
        val problem = when {
            draft.outcome == null || draft.rating == null -> R.string.outcomes_choose_both
            draft.comment.trim().length > MAX_COMMENT -> R.string.outcomes_shorten
            else -> null
        }
        if (problem != null) {
            state = state.copy(notice = Notice(connectionId, problem))
            return
        }
        val sent = draft.copy(comment = draft.comment.trim())
        // A changed outcome is a new one: the server refuses an old key with other words.
        val key = unanswered[connectionId]?.takeIf { it.first == sent }?.second ?: UUID.randomUUID().toString()
        unanswered[connectionId] = sent to key
        state = state.copy(sending = connectionId, notice = null)
        // A read already under way would show the state from before.
        asked++
        viewModelScope.launch {
            var saved: Feedback? = null
            var failure: MemberFailure? = null
            try { saved = withContext(io) { api.record(connectionId, sent, key) } } catch (problem: MemberFailure) {
                failure = problem
            }
            val refusal = failure?.takeIf { it.refused || it.status == 400 }
            if (saved != null || refusal != null) unanswered.remove(connectionId)
            read()
            // After a lost answer, what the server lists says whether it arrived.
            val record = saved ?: state.record(connectionId)
            val text = when {
                saved != null -> recordedText(saved)
                refusal != null -> outcomeRefusalText(refusal.code)
                record != null -> recordedText(record)
                else -> R.string.outcomes_unconfirmed
            }
            if (saved != null) forget(connectionId)
            state = state.copy(notice = Notice(connectionId, text), sending = null)
        }
    }

    private fun forget(connectionId: String) {
        unanswered.remove(connectionId)
        state = state.copy(drafts = state.drafts - connectionId)
    }

    private suspend fun read() {
        val ticket = ++asked
        state = state.copy(loading = state.records == null)
        try {
            val records = withContext(io) { api.mine() }
            if (ticket != asked) return
            state = state.copy(records = records, loading = false, loadFailure = null)
            for (record in records) {
                if (record.connectionId in unanswered) state = state.copy(
                    notice = Notice(record.connectionId, recordedText(record)))
                if (record.connectionId in state.drafts) forget(record.connectionId)
            }
        } catch (failure: MemberFailure) {
            if (ticket != asked) return
            // What was shown may no longer be this member's to see.
            state = state.copy(records = null, loading = false, loadFailure = memberFailureText(failure.code))
        }
    }
}

@StringRes
private fun recordedText(record: Feedback) =
    if (record.unsafe) R.string.outcomes_recorded_safety else R.string.outcomes_recorded

/** Why the server said no. Nothing was recorded. */
@StringRes
internal fun outcomeRefusalText(code: String): Int = when (code) {
    "OUTCOME_FEEDBACK_ALREADY_SUBMITTED" -> R.string.outcomes_refused_already
    "OUTCOME_FEEDBACK_NOT_AVAILABLE" -> R.string.outcomes_refused_not_completed
    "INVALID_OUTCOME_FEEDBACK" -> R.string.outcomes_refused_invalid
    "OUTCOME_FEEDBACK_FORBIDDEN" -> R.string.offers_refused_forbidden
    else -> inboxRefusalText(code)
}
