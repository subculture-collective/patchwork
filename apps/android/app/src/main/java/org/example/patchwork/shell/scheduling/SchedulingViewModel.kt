package org.example.patchwork.shell.scheduling

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneId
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

/** Something to tell the member about one connection. [done] means it says that a change was made. */
data class Notice(val connectionId: String, @StringRes val text: Int, val done: Boolean = false)

/**
 * [zone] is the phone's. [windows] is missing until the server has sent it and after it could not be read again.
 * [drafts] are by connection, and [sending] is the connection whose change is on its way.
 */
data class SchedulingState(
    val zone: ZoneId, val windows: List<Window>? = null, val drafts: Map<String, Draft> = emptyMap(),
    val loading: Boolean = false, val sending: String? = null, @StringRes val loadFailure: Int? = null,
    val notice: Notice? = null) {
    fun window(connectionId: String) = windows?.find { it.connectionId == connectionId }
    override fun toString() = "SchedulingState(redacted)"
}

/** The server lets a member write the first window, or answer a waiting one with another. */
fun Window?.canPropose(did: String) = this == null || status == WindowStatus.PROPOSED && recipient == did

fun Window.allows(decision: Decision, did: String) = when (decision) {
    Decision.ACCEPT, Decision.DECLINE -> status == WindowStatus.PROPOSED && recipient == did
    Decision.CANCEL -> status == WindowStatus.CONFIRMED
}

interface SchedulingActions {
    fun reload()
    fun edit(connectionId: String, draft: Draft)
    fun propose(connectionId: String)
    /** [version] is the one of the window the member was looking at. */
    fun decide(connectionId: String, decision: Decision, version: Int)
}

/** Belongs to the signed-in member, so everything picked and read goes when they sign out or someone else signs in. */
class SchedulingViewModel(
    private val api: SchedulingApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val phoneZone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Instant = Instant::now
) : ViewModel(scope), SchedulingActions {
    var state by mutableStateOf(SchedulingState(named(phoneZone())))
        private set
    // What was sent without a clear answer, and the key it went with. The server applies a key once.
    private val unanswered = mutableMapOf<String, Pair<Command, String>>()
    // Only the answer to the newest read is shown.
    private var asked = 0

    override fun reload() {
        state = state.copy(zone = named(phoneZone()))
        // Sending reads for itself when it is done.
        if (state.sending == null) viewModelScope.launch { read() }
    }

    override fun edit(connectionId: String, draft: Draft) {
        if (state.sending != null) return
        val phone = named(phoneZone())
        val empty = draft.start.local.isEmpty() && draft.end.local.isEmpty()
        state = state.copy(zone = phone, notice = null,
            drafts = state.drafts + (connectionId to draft.copy(zone = if (empty) null else draft.zone ?: phone)))
    }

    override fun propose(connectionId: String) {
        if (state.sending != null || state.windows == null) return
        val current = state.window(connectionId)
        if (!current.canPropose(api.did)) return
        val draft = state.drafts[connectionId] ?: Draft()
        val zone = draft.zone ?: state.zone
        val (problem, times) = draft.check(zone, now())
        if (times == null) {
            state = state.copy(notice = Notice(connectionId, problemText(problem!!)))
            return
        }
        send(Command.Propose(connectionId, times.first, times.second, zone.id, current?.version))
    }

    override fun decide(connectionId: String, decision: Decision, version: Int) {
        if (state.sending != null) return
        val current = state.window(connectionId) ?: return
        if (current.version != version || !current.allows(decision, api.did)) return
        send(Command.Decide(connectionId, decision, version))
    }

    private fun send(command: Command) {
        val id = command.connectionId
        val key = unanswered[id]?.takeIf { it.first == command }?.second ?: UUID.randomUUID().toString()
        unanswered[id] = command to key
        state = state.copy(sending = id, notice = null)
        // A read already under way would show the state from before.
        asked++
        viewModelScope.launch {
            var saved: Window? = null
            var failure: MemberFailure? = null
            try { saved = withContext(io) { api.send(command, key) } } catch (problem: MemberFailure) { failure = problem }
            val refusal = failure?.takeIf { it.refused || it.status == 400 }
            if (saved != null || refusal != null) unanswered.remove(id)
            read()
            // After a lost answer, what the server lists says whether it arrived.
            val done = saved != null || refusal == null && command.landed(state.window(id), api.did)
            if (done) finish(command)
            state = state.copy(sending = null, notice = Notice(id, when {
                done -> doneText(command)
                refusal != null -> schedulingRefusalText(refusal.code)
                else -> R.string.offers_unconfirmed
            }, done))
        }
    }

    private fun finish(command: Command) {
        unanswered.remove(command.connectionId)
        if (command is Command.Propose) state = state.copy(drafts = state.drafts - command.connectionId)
    }

    private suspend fun read() {
        val ticket = ++asked
        state = state.copy(loading = state.windows == null)
        try {
            val windows = withContext(io) { api.windows() }
            if (ticket != asked) return
            state = state.copy(windows = windows, loading = false, loadFailure = null)
            for ((command, _) in unanswered.values.toList()) {
                if (command.landed(state.window(command.connectionId), api.did)) {
                    finish(command)
                    state = state.copy(notice = Notice(command.connectionId, doneText(command), done = true))
                }
            }
        } catch (failure: MemberFailure) {
            if (ticket != asked) return
            // What was shown may no longer be this member's to see.
            state = state.copy(windows = null, loading = false, loadFailure = listFailureText(failure.code))
        }
    }
}

@StringRes
private fun problemText(problem: Problem): Int = when (problem) {
    Problem.MISSING -> R.string.scheduling_problem_missing
    Problem.SKIPPED -> R.string.scheduling_skipped
    Problem.REPEATED -> R.string.scheduling_repeated
    Problem.ORDER -> R.string.scheduling_problem_order
    Problem.PAST -> R.string.scheduling_problem_past
    Problem.TOO_LONG -> R.string.scheduling_problem_long
}

@StringRes
private fun doneText(command: Command): Int = when (command) {
    is Command.Propose -> R.string.scheduling_sent
    is Command.Decide -> when (command.decision) {
        Decision.ACCEPT -> R.string.scheduling_accepted
        Decision.DECLINE -> R.string.scheduling_declined
        Decision.CANCEL -> R.string.scheduling_cancelled
    }
}

/** The server refuses the whole list when any one of the member's connections may not be shown. */
@StringRes
private fun listFailureText(code: String): Int = when (code) {
    "PARTICIPANTS_BLOCKED", "PARTICIPANT_DEACTIVATED", "COORDINATION_QUARANTINED" -> R.string.scheduling_list_refused
    else -> memberFailureText(code)
}

/** Why the server said no. Nothing was changed. */
@StringRes
internal fun schedulingRefusalText(code: String): Int = when (code) {
    "STALE_SCHEDULE", "SCHEDULE_NOT_PENDING", "SCHEDULE_NOT_CONFIRMED", "SCHEDULE_NOT_FOUND" -> R.string.offers_changed
    "SCHEDULE_NOT_PROPOSABLE" -> R.string.scheduling_closed
    "SCHEDULE_CONFLICT" -> R.string.scheduling_refused_conflict
    "SCHEDULE_EXPIRED" -> R.string.scheduling_refused_expired
    "COUNTER_PROPOSAL_FORBIDDEN", "SCHEDULE_DECISION_FORBIDDEN" -> R.string.offers_refused_forbidden
    "INVALID_INTERVAL" -> R.string.scheduling_refused_interval
    "TIMEZONE_OFFSET_MISMATCH" -> R.string.scheduling_refused_offset
    "INVALID_TIMEZONE" -> R.string.scheduling_refused_zone
    else -> inboxRefusalText(code)
}
