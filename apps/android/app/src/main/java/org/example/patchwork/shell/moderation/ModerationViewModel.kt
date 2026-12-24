package org.example.patchwork.shell.moderation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.member.MemberFailure

/** The web console's four filters. Null means all. */
data class Filters(val status: CaseStatus? = null, val priority: Priority? = null, val appeal: Appeal? = null,
    val type: SubjectType? = null) {
    fun match(case: Case) =
        // New evidence on a resolved case waits for someone too.
        (status == null || case.state.status == status || (status == CaseStatus.QUEUED && case.newEvidence)) &&
            (priority == null || case.priority == priority) && (appeal == null || case.state.appeal == appeal) &&
            (type == null || case.type == type)
}

/** After CHANGED, DECIDED_BY_OTHER and NEW_REPORT nothing of this person was applied. */
enum class CaseNotice { RECORDED, CHANGED, DECIDED_BY_OTHER, NEW_REPORT, UNANSWERED, NOT_RECORDED, REFUSED, NO_SCREEN_LOCK, NOT_UNLOCKED }

/**
 * The open case. [case] is null when the server no longer has it. [asking] is the action to confirm. [unanswered] is a
 * decision that may have been recorded; until that is known, no other can be made. [other] is what someone else decided.
 */
data class OpenCase(val uri: String, val case: Case?, val audit: List<AuditEntry>? = null, val loading: Boolean = false,
    val failure: String? = null, val reason: String = "", val asking: CaseAction? = null, val sending: Boolean = false,
    val unanswered: Decision? = null, val resend: Boolean = false, val notice: CaseNotice? = null,
    val refusal: String? = null, val other: AuditEntry? = null) {
    override fun toString() = "OpenCase(redacted)"

    /** True when [case] is what the server said last, so a decision about it can start. */
    val ready get() = case != null && !loading && failure == null && !sending && unanswered == null
}

const val CASES_SHOWN = 50

data class ModerationState(val denied: Boolean = false, val loading: Boolean = false, val queue: List<Case>? = null,
    val failure: String? = null, val filters: Filters = Filters(), val shown: Int = CASES_SHOWN, val open: OpenCase? = null,
    val pausing: Boolean = false) {
    override fun toString() = "ModerationState(redacted)"
}

/** Everything here stays in memory, for the member who is signed in and only while the screen is open. */
class ModerationViewModel(private val api: ModerationApi, scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO, private val gate: UnlockGate = UnlockGate()) : ViewModel(scope) {
    var state by mutableStateOf(ModerationState())
        private set
    val pause = PauseModel(api, viewModelScope, io, gate, ::deny)

    // An answer counts only for the screen that asked for it.
    private var listing = 0
    private var looking = 0

    fun start() { if (state.queue == null && !state.loading && !state.denied) loadQueue() }

    fun loadQueue() {
        val own = ++listing
        state = state.copy(loading = true, failure = null)
        viewModelScope.launch {
            val answer = runCatching { withContext(io) { api.queue() } }
            if (own != listing) return@launch
            if (refusesAccess(answer.exceptionOrNull())) return@launch deny()
            state = state.copy(loading = false, queue = answer.getOrNull() ?: state.queue, failure = answer.exceptionOrNull()?.code())
        }
    }

    fun filter(filters: Filters) { state = state.copy(filters = filters, shown = CASES_SHOWN) }
    fun showMore() { state = state.copy(shown = state.shown + CASES_SHOWN) }

    fun showPause(shown: Boolean) {
        gate.cancel()
        pause.clear()
        state = state.copy(pausing = shown)
        if (shown) pause.load()
    }

    fun open(case: Case) {
        gate.cancel()
        state = state.copy(open = OpenCase(case.uri, case))
        look()
    }

    /** Back to the queue, read again because the case may have changed. */
    fun close() {
        gate.cancel()
        looking++
        state = state.copy(open = null)
        loadQueue()
    }

    fun edit(reason: String) { change { if (sending) this else copy(reason = reason) } }

    fun ask(action: CaseAction) {
        change {
            if (ready && reason.isNotBlank() && action in case!!.offered()) copy(asking = action, notice = null, refusal = null, other = null)
            else this
        }
    }

    fun cancel() {
        if (state.open?.sending == true) return
        gate.cancel()
        change { copy(asking = null) }
    }

    /** Sends the decision the person has just confirmed. */
    fun confirm(lock: DeviceLock) {
        val open = state.open ?: return
        val action = open.asking ?: return
        if (open.ready) unlockAndSend(Decision(open.uri, action, open.reason.trim(), open.case!!.updatedAt), lock)
    }

    /** Sends the same decision again, because its answer was lost. */
    fun sendAgain(lock: DeviceLock) {
        val open = state.open ?: return
        if (open.resend && !open.sending && !open.loading) unlockAndSend(open.unanswered ?: return, lock)
    }

    private fun unlockAndSend(decision: Decision, lock: DeviceLock) {
        gate.pass(lock, { problem ->
            change { copy(asking = null, notice = if (problem == UnlockProblem.NO_SCREEN_LOCK) CaseNotice.NO_SCREEN_LOCK else CaseNotice.NOT_UNLOCKED) }
        }) { send(decision) }
    }

    private fun send(decision: Decision) {
        val own = ++looking
        val again = state.open?.unanswered != null
        change { copy(sending = true, loading = false, notice = null, refusal = null) }
        viewModelScope.launch {
            val answer = runCatching { withContext(io) { api.decide(decision) } }
            if (own != looking) return@launch
            val failure = answer.exceptionOrNull()
            if (refusesAccess(failure)) return@launch deny()
            val before = state.open ?: return@launch
            change { copy(sending = false, asking = null) }
            when {
                failure == null -> {
                    change { copy(case = answer.getOrThrow(), unanswered = null, reason = "", notice = CaseNotice.RECORDED) }
                    look()
                }
                failure.code() == CASE_CHANGED -> {
                    change { copy(unanswered = null, notice = CaseNotice.CHANGED) }
                    look { found -> found.changedSince(decision.seen, before.audit) }
                }
                // A refusal of the second attempt says nothing about the first.
                failure.unclear() || again -> change {
                    // The server repeats a stored failure for the same key, so sending that again cannot help.
                    copy(unanswered = decision, resend = (failure as? MemberFailure)?.status != 500, notice = CaseNotice.UNANSWERED)
                }
                else -> {
                    change { copy(notice = CaseNotice.REFUSED, refusal = failure.code()) }
                    if (failure.code() == CASE_MISSING) look()
                }
            }
        }
    }

    /** Reads the case and its audit trail again, and settles a decision whose answer was lost. */
    fun lookAgain() {
        val open = state.open ?: return
        if (open.sending) return
        val decision = open.unanswered ?: return look()
        look { found ->
            when {
                found.audit.orEmpty().any { it.key == decision.key } ->
                    found.copy(unanswered = null, reason = "", notice = CaseNotice.RECORDED)
                // Nothing is left that could say what became of it.
                found.case == null -> found.copy(unanswered = null, notice = null)
                found.case.updatedAt != decision.seen ->
                    found.copy(unanswered = null).changedSince(decision.seen, open.audit)
                !open.resend -> found.copy(unanswered = null, notice = CaseNotice.NOT_RECORDED)
                else -> found
            }
        }
    }

    private fun look(settle: (OpenCase) -> OpenCase = { it }) {
        gate.cancel()
        val own = ++looking
        val uri = state.open?.uri ?: return
        change { copy(loading = true, asking = null, failure = null) }
        viewModelScope.launch {
            val answer = runCatching {
                withContext(io) {
                    val case = try { api.case(uri) } catch (failure: MemberFailure) { if (failure.code == CASE_MISSING) null else throw failure }
                    case to if (case == null) emptyList() else api.audit(uri)
                }
            }
            if (own != looking) return@launch
            if (refusesAccess(answer.exceptionOrNull())) return@launch deny()
            answer.onSuccess { (case, audit) -> change { settle(copy(case = case, audit = audit, loading = false)) } }
                .onFailure { change { copy(loading = false, failure = it.code()) } }
        }
    }

    /** Names the decision that came in between, or else the new report that changed the case. */
    private fun OpenCase.changedSince(seen: String, known: List<AuditEntry>?): OpenCase {
        val ids = known?.map { it.id }?.toSet()
        val other = audit.orEmpty().firstOrNull { if (ids != null) it.id !in ids else it.after(seen) }
        return copy(other = other, notice = when {
            other != null -> CaseNotice.DECIDED_BY_OTHER
            case != null -> CaseNotice.NEW_REPORT
            else -> CaseNotice.CHANGED
        })
    }

    private fun AuditEntry.after(seen: String) =
        runCatching { Instant.parse(at).isAfter(Instant.parse(seen)) }.getOrDefault(false)

    private fun change(edit: OpenCase.() -> OpenCase) { state = state.copy(open = state.open?.edit()) }

    private fun refusesAccess(failure: Throwable?) = (failure as? MemberFailure)?.status == 403

    /** The server says this person may not be here, so nothing it showed them stays. */
    fun deny() {
        leave()
        state = ModerationState(denied = true)
    }

    /** The screen closed. What it showed and what was typed go; answers still on their way do nothing. */
    fun leave() {
        gate.cancel()
        listing++
        looking++
        pause.clear()
        state = ModerationState()
    }

    override fun onCleared() = leave()
}
