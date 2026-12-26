package org.example.patchwork.shell.admintools

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.corrections.CorrectionText
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.moderation.DeviceLock
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.moderation.UnlockProblem
import org.example.patchwork.shell.moderation.code
import org.example.patchwork.shell.moderation.unclear

/**
 * UNANSWERED: the answer was lost and the list has not been read since. The others after a lost answer say what the
 * list showed: MAYBE_MADE for a new address, which is lost in any case, NOT_YET when nothing changed, and UNSURE.
 */
enum class AdminNotice { DONE, ALREADY, CHANGED, UNANSWERED, MAYBE_MADE, NOT_YET, UNSURE, REFUSED, NO_SCREEN_LOCK, NOT_UNLOCKED }

/** The server runs without this service, so nothing was changed and there is no list. */
internal val offCodes = setOf("SIGNUP_INVITATIONS_UNAVAILABLE", "PAYMENTS_UNAVAILABLE")

/** What was typed. [target] is the organization that a decision about donations is for. */
data class AdminForm(val hours: Int = 24, val recipient: String = "", val page: String = "", val target: Recipient? = null,
    val reason: String = "") {
    override fun toString() = "AdminForm(redacted)"
    val recipientValid get() = recipient.trimmed().length in 3..200
    val pageValid get() = page.isNotBlank() && CorrectionText(source = page.trimmed()).sourceValid
    val reasonValid get() = reason.trimmed().length in 1..MAX_REASON

    /** Suspending or restoring, whichever is possible for [target] as the server described it last. */
    val decision: Act? get() = target?.let {
        when (it.status) {
            DonationStatus.SUSPENDED -> Restore(it, reason.trimmed())
            DonationStatus.ACTIVE, DonationStatus.ONBOARDING -> Suspend(it, reason.trimmed())
            else -> null
        }
    }

    companion object { const val MAX_REASON = 2000 }
}

/** [act] is what the last [notice] is about. [fresh] are entries that appeared since a request whose answer was lost. */
data class AdminState(val denied: Boolean = false, val loading: Boolean = false, val items: List<AdminItem>? = null,
    val failure: String? = null, val form: AdminForm = AdminForm(), val asking: Act? = null, val sending: Boolean = false,
    val lost: Act? = null, val secret: Secret? = null, val act: Act? = null, val notice: AdminNotice? = null,
    val refusal: String? = null, val fresh: Set<String> = emptySet()) {
    override fun toString() = "AdminState(redacted)"

    /** True when [items] is what the server said last, so that the next step does not start from a guess. */
    val ready get() = !denied && !loading && !sending && failure == null && items != null && lost == null
}

/**
 * One list of an administrator, read by [list], and the changes to it. Everything stays in memory, for the member who
 * is signed in and only while the list is open. After every change the list is read again, because only that is certain.
 */
class AdminToolViewModel(private val api: AdminToolsApi, scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO, private val gate: UnlockGate = UnlockGate(),
    private val list: AdminToolsApi.() -> List<AdminItem>) : ViewModel(scope) {
    var state by mutableStateOf(AdminState())
        private set

    // An answer counts only for the screen that asked for it.
    private var generation = 0

    fun start() { if (state.items == null && !state.loading && !state.denied && !state.sending) load() }

    fun refresh() {
        if (state.loading || state.sending || state.asking != null) return
        if (state.lost == null) state = state.copy(notice = null, refusal = null, fresh = emptySet())
        load()
    }

    private fun load() {
        val own = ++generation
        state = state.copy(loading = true, failure = null)
        viewModelScope.launch {
            val answer = runCatching { withContext(io) { api.list() } }
            if (own != generation) return@launch
            if (refusesAccess(answer.exceptionOrNull())) return@launch deny()
            answer.onSuccess(::show).onFailure {
                val code = it.code()
                state = state.copy(loading = false, failure = code, items = state.items.takeIf { code !in offCodes })
            }
        }
    }

    private fun show(items: List<AdminItem>) {
        val before = state
        state = state.copy(loading = false, items = items, lost = null,
            // An address that no longer works is not worth keeping.
            secret = before.secret?.takeIf { shown -> items.none { it.id == shown.id && !it.open } })
        before.lost?.let { settle(it, before.items ?: items, items) }
        val target = state.form.target ?: return
        val now = items.find { it.id == target.id } as? Recipient
        if (now?.status == target.status) state = state.copy(form = state.form.copy(target = now))
        else {
            // What was written for one decision must not be sent with the opposite one.
            state = state.copy(form = AdminForm())
            if (state.notice == null) state = state.copy(notice = AdminNotice.CHANGED)
        }
    }

    /** What became of [act], whose answer was lost, as far as the list tells. */
    private fun settle(act: Act, before: List<AdminItem>, items: List<AdminItem>) {
        fun now(item: AdminItem) = items.find { it.id == item.id }
        val notice = when (act) {
            is Create -> AdminNotice.MAYBE_MADE
            is Revoke -> now(act.item).let {
                when {
                    it == null -> AdminNotice.UNSURE
                    it.open -> AdminNotice.NOT_YET
                    it is Invitation && it.status == InvitationStatus.REVOKED || it is ProviderLink && it.status == LinkStatus.REVOKED -> AdminNotice.DONE
                    else -> AdminNotice.UNSURE
                }
            }
            is Suspend -> (now(act.recipient) as? Recipient).let {
                when {
                    it?.status == DonationStatus.SUSPENDED -> if (it.reason == act.reason) AdminNotice.DONE else AdminNotice.ALREADY
                    it?.updatedAt == act.recipient.updatedAt -> AdminNotice.NOT_YET
                    else -> AdminNotice.UNSURE
                }
            }
            // No route says who restored them, so a change alone proves nothing.
            is Restore -> if ((now(act.recipient) as? Recipient)?.updatedAt == act.recipient.updatedAt) AdminNotice.NOT_YET else AdminNotice.UNSURE
        }
        val known = before.map { it.id }.toSet()
        state = state.copy(act = act, notice = notice, refusal = null,
            fresh = if (act is Create) items.map { it.id }.filter { it !in known }.toSet() else emptySet())
    }

    fun edit(change: AdminForm.() -> AdminForm) {
        if (!state.sending && state.asking == null && state.lost == null) state = state.copy(form = state.form.change())
    }

    /** Opens the decision about [recipient], and reads again how many gifts it is about. */
    fun choose(recipient: Recipient) {
        if (!state.ready || state.asking != null) return
        state = state.copy(form = AdminForm(target = recipient), notice = null, refusal = null)
        if (state.form.decision == null) state = state.copy(form = AdminForm()) else load()
    }

    fun putBack() = edit { AdminForm() }

    fun ask(act: Act) {
        if (state.ready && state.asking == null) state = state.copy(asking = act, notice = null, refusal = null, fresh = emptySet())
    }

    /** Closes the question. A request that has left cannot be taken back this way. */
    fun cancel() {
        if (state.sending) return
        gate.cancel()
        state = state.copy(asking = null)
    }

    /** Sends what the person has just confirmed. */
    fun confirm(lock: DeviceLock) {
        val act = state.asking ?: return
        if (!state.ready) return
        gate.pass(lock, { problem ->
            state = state.copy(asking = null, act = act,
                notice = if (problem == UnlockProblem.NO_SCREEN_LOCK) AdminNotice.NO_SCREEN_LOCK else AdminNotice.NOT_UNLOCKED)
        }) { send(act) }
    }

    private fun send(act: Act) {
        val own = ++generation
        state = state.copy(sending = true)
        viewModelScope.launch {
            val answer = runCatching { withContext(io) { api.perform(act) } }
            if (own != generation) return@launch
            val failure = answer.exceptionOrNull()
            if (refusesAccess(failure)) return@launch deny()
            val code = failure?.code()
            state = state.copy(sending = false, asking = null, act = act, refusal = null)
            state = when {
                failure == null -> state.copy(notice = AdminNotice.DONE, form = AdminForm(), secret = answer.getOrNull() ?: state.secret)
                code == ALREADY_SUSPENDED -> state.copy(notice = AdminNotice.ALREADY, form = AdminForm())
                // An earlier address may be for somebody else, and must not be taken for the one that is lost.
                failure.unclear() && code !in offCodes -> state.copy(notice = AdminNotice.UNANSWERED, lost = act,
                    secret = state.secret.takeUnless { act is Create })
                else -> state.copy(notice = AdminNotice.REFUSED, refusal = code)
            }
            load()
        }
    }

    private fun refusesAccess(failure: Throwable?) = (failure as? MemberFailure)?.status == 403

    /** The server says this person may not be here, so nothing it showed them stays. */
    fun deny() {
        leave()
        state = AdminState(denied = true)
    }

    /** The list closed. What it showed, the new address and what was typed go; answers still on their way do nothing. */
    fun leave() {
        gate.cancel()
        generation++
        state = AdminState()
    }

    override fun onCleared() = leave()
}
