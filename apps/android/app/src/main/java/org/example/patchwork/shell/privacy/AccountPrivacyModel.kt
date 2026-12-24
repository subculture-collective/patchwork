package org.example.patchwork.shell.privacy

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.auth.AccountSession
import org.example.patchwork.shell.auth.Closure
import org.example.patchwork.shell.member.MemberApi

enum class PrivacyWork { EXPORTING, CLOSING, CHECKING }

/** Where a request to close the account stands. After UNKNOWN nobody can say yet whether it worked. */
enum class CloseStep { ASKING, REFUSED, UNKNOWN, STILL_OPEN }

data class AccountPrivacyState(
    val work: PrivacyWork? = null,
    val export: ExportResult? = null,
    val choice: CloseAccount? = null,
    val understood: Boolean = false,
    val step: CloseStep = CloseStep.ASKING,
    val refusal: String? = null,
)

interface AccountPrivacyActions {
    fun choose(action: CloseAccount?)
    fun understand(understood: Boolean)
    fun confirm()
    fun check()
    fun signInAgain()
}

/** Belongs to the signed-in member. It never holds the export, only how saving it went. */
class AccountPrivacyModel(
    private val api: MemberApi,
    private val did: String,
    private val session: AccountSession,
    scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel(scope), AccountPrivacyActions {
    var state by mutableStateOf(AccountPrivacyState())
        private set
    private var picking = false
    private val keys = mutableMapOf<CloseAccount, String>()

    /** Call before the file picker opens. */
    fun picking() {
        picking = true
        state = state.copy(export = null)
    }

    fun noPicker() {
        picking = false
        state = state.copy(export = ExportResult(EXPORT_NOT_WRITTEN))
    }

    /** [file] is null when the person cancelled. A file this member did not ask for is never filled. */
    fun picked(file: ExportFile?) {
        val asked = picking
        picking = false
        if (file == null) return
        state = state.copy(work = PrivacyWork.EXPORTING, export = null)
        viewModelScope.launch {
            val member = coroutineContext.job
            // Signing out must not stop this halfway, or an unfinished file would stay behind.
            val result = withContext(NonCancellable + io) {
                if (asked) saveExport(api, did, file) { member.isActive }
                else ExportResult(EXPORT_INTERRUPTED, leftover = !file.discard())
            }
            state = state.copy(work = null, export = result)
        }
    }

    override fun choose(action: CloseAccount?) {
        // Without an answer there is nothing to cancel or swap: the account may already be closed.
        if (state.work != null || state.step == CloseStep.UNKNOWN) return
        state = AccountPrivacyState(export = state.export, choice = action)
    }

    override fun understand(understood: Boolean) {
        if (state.work == null) state = state.copy(understood = understood)
    }

    /** Sends the request, or the same one again after a lost answer. */
    override fun confirm() {
        val action = state.choice ?: return
        if (state.work != null || (action == CloseAccount.DELETE && !state.understood)) return
        val key = keys.getOrPut(action) { UUID.randomUUID().toString() }
        val before = state.step
        state = state.copy(work = PrivacyWork.CLOSING, refusal = null)
        var refusal: String? = null
        session.close(action.notice, { requestClose(api, action, key).also { refusal = it.code }.closure }) { closure ->
            state = when (closure) {
                Closure.CONFIRMED -> AccountPrivacyState()
                Closure.UNANSWERED -> state.copy(work = null, step = CloseStep.UNKNOWN)
                // A refusal says nothing about an earlier request, unless it came from a session that still works.
                Closure.REFUSED, Closure.SESSION_ENDED ->
                    if (before == CloseStep.UNKNOWN && refusal != STEP_UP) state.copy(work = null)
                    else state.copy(work = null, step = CloseStep.REFUSED, refusal = refusal ?: "SESSION_EXPIRED")
            }
        }
    }

    override fun check() {
        if (state.work != null || state.step != CloseStep.UNKNOWN) return
        state = state.copy(work = PrivacyWork.CHECKING)
        session.check { open ->
            state = state.copy(work = null, step = if (open) CloseStep.STILL_OPEN else CloseStep.UNKNOWN)
        }
    }

    override fun signInAgain() {
        if (state.work == null) session.signInAgain()
    }
}
