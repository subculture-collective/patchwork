package org.example.patchwork.shell.safety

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
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.posting.limit

/**
 * How far a request has come. [unconfirmed] means that an earlier try had no answer and may have arrived.
 * [message] says why the last try failed or, when [done], what happened.
 */
data class Progress(val busy: Boolean = false, val unconfirmed: Boolean = false, val done: Boolean = false,
    @StringRes val message: Int? = null)

/** A report being written about the post or profile at [uri]. */
data class Report(val uri: String, val reason: ReportReason? = null, val details: String = "",
    val progress: Progress = Progress()) {
    // What was reported, and why, is private and may not reach a log.
    override fun toString() = "Report(redacted)"
}

data class Block(val did: String, val name: String?, val progress: Progress = Progress()) {
    override fun toString() = "Block(redacted)"
}

/** [blocked] holds who was blocked since the app started. The server has no list to read. */
data class SafetyState(val report: Report? = null, val block: Block? = null, val blocked: Set<String> = emptySet()) {
    override fun toString() = "SafetyState(redacted)"
}

interface SafetyActions {
    val did: String
    val state: SafetyState
    fun startReport(uri: String)
    fun edit(reason: ReportReason?, details: String)
    fun report()
    fun startBlock(did: String, name: String?)
    fun block()
    /** Closes the open question. Nothing written in it is kept. */
    fun close()
}

/**
 * Reports and blocks. It lives in [org.example.patchwork.shell.member.Member.kept], because a block clears the
 * member's other screens with [startOver] and still has to say how it went. Signing out clears it as well.
 */
class SafetyViewModel(
    private val api: SafetyApi, override val did: String, private val startOver: () -> Unit,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), SafetyActions {
    override var state by mutableStateOf(SafetyState())
        private set
    private var reportKey = ""
    // One key for each person until the server confirms the block, also after its question was closed.
    private val blockKeys = mutableMapOf<String, String>()
    private val busy get() = state.report?.progress?.busy == true || state.block?.progress?.busy == true

    override fun startReport(uri: String) {
        if (busy || author(uri) == null) return
        reportKey = UUID.randomUUID().toString()
        state = state.copy(report = Report(uri), block = null)
    }

    override fun edit(reason: ReportReason?, details: String) {
        val report = state.report ?: return
        // A try without an answer may have arrived, so only the same words may follow it.
        if (report.progress.run { busy || unconfirmed || done }) return
        state = state.copy(report = report.copy(reason = reason, details = details.limit(DETAILS_MAX), progress = Progress()))
    }

    override fun report() {
        val report = state.report ?: return
        val reason = report.reason ?: return
        if (report.progress.busy || report.progress.done) return
        val key = reportKey
        fun show(progress: Progress) { state = state.copy(report = report.copy(progress = progress)) }
        val before = report.progress
        show(Progress(busy = true, unconfirmed = before.unconfirmed))
        viewModelScope.launch {
            try {
                val created = withContext(io) { api.report(report.uri, reason, report.details, key) }
                // What was written is not needed any more.
                state = state.copy(report = Report(report.uri, progress = Progress(done = true,
                    message = if (created) R.string.safety_reported else R.string.safety_reported_already)))
            } catch (failure: MemberFailure) {
                show(failed(before, failure, R.string.safety_report_refused, R.string.safety_report_unconfirmed))
            }
        }
    }

    override fun startBlock(did: String, name: String?) {
        if (busy || did == this.did) return
        state = state.copy(report = null, block = Block(did, name, if (did in blockKeys)
            Progress(unconfirmed = true, message = R.string.safety_block_unconfirmed) else Progress()))
    }

    override fun block() {
        val block = state.block ?: return
        val before = block.progress
        if (before.busy || before.done) return
        val key = blockKeys[block.did] ?: UUID.randomUUID().toString()
        fun show(progress: Progress) { state = state.copy(block = block.copy(progress = progress)) }
        show(Progress(busy = true, unconfirmed = before.unconfirmed))
        viewModelScope.launch {
            try {
                val created = withContext(io) { api.block(block.did, key) }
                blockKeys.remove(block.did)
                startOver()
                state = state.copy(blocked = state.blocked + block.did)
                show(Progress(done = true, message = if (created) R.string.safety_blocked else R.string.safety_blocked_already))
            } catch (failure: MemberFailure) {
                val progress = failed(before, failure, R.string.safety_block_refused, R.string.safety_block_unconfirmed)
                if (progress.unconfirmed) {
                    blockKeys[block.did] = key
                    // The block may stand, so nothing of that person stays on screen until the server is asked again.
                    startOver()
                }
                show(progress)
            }
        }
    }

    override fun close() { if (!busy) state = state.copy(report = null, block = null) }

    /** After a clear refusal nothing was saved, unless an [before] try without an answer had arrived. */
    private fun failed(before: Progress, failure: MemberFailure, @StringRes refused: Int, @StringRes unconfirmed: Int): Progress {
        val clear = failure.status in 400..499
        val known = memberFailureText(failure.code)
        return Progress(unconfirmed = before.unconfirmed || !clear, message = when {
            !clear -> unconfirmed
            failure.status == 429 -> R.string.safety_too_many
            known == R.string.member_failed -> refused
            else -> known
        })
    }
}

/** What the server says about pauses. It belongs to the app, not to a member. */
class ServiceViewModel(
    private val load: () -> ServiceState = PublicApi(BuildConfig.API_BASE_URL).let { { serviceState(it) } },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope) {
    var state by mutableStateOf(ServiceState())
        private set

    fun check() {
        if (state.checking) return
        val before = state
        state = before.copy(checking = true)
        viewModelScope.launch {
            val now = withContext(io) { load() }
            // A pause ends when the server says so, not when it cannot be asked.
            state = if (before.service == Service.PAUSED && now.service != Service.RUNNING && now.service != Service.PAUSED)
                before.copy(checking = false) else now
        }
    }
}
