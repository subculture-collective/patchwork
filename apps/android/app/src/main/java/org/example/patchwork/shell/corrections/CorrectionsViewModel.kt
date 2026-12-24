package org.example.patchwork.shell.corrections

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

/**
 * The report about one listing. [receipt] is set while a report is on its way, after one that got
 * no answer, and once it is [sent]. It is dropped after a clear refusal.
 */
data class Report(val category: String = correctionCategories.first(), val text: CorrectionText = CorrectionText(),
    val receipt: String? = null, val busy: Boolean = false, val sent: Boolean = false, @StringRes val message: Int? = null) {
    /** An earlier try got no answer, so the server may already have this report. */
    val unanswered get() = receipt != null && !busy && !sent

    override fun toString() = "Report(redacted)"
}

/** Checking one report with a receipt. */
data class Lookup(val receipt: String = "", val correction: Correction? = null, val busy: Boolean = false,
    @StringRes val message: Int? = null) {
    override fun toString() = "Lookup(redacted)"
}

/** The answer being written to a reviewer who asked for more. */
data class FollowUp(val text: CorrectionText = CorrectionText(), val busy: Boolean = false,
    @StringRes val message: Int? = null)

data class MyReports(val items: List<Correction>? = null, val page: Int = 1, val hasNext: Boolean = false,
    val busy: Boolean = false, @StringRes val failure: Int? = null)

/** [reports] are by listing, [lookups] by the listing they are on ("" away from one), [followUps] by report. */
data class CorrectionsState(val reports: Map<String, Report> = emptyMap(), val lookups: Map<String, Lookup> = emptyMap(),
    val followUps: Map<String, FollowUp> = emptyMap(), val mine: MyReports = MyReports()) {
    fun report(uri: String) = reports[uri] ?: Report()
    fun lookup(place: String) = lookups[place] ?: Lookup()
    fun followUp(id: String) = followUps[id] ?: FollowUp()
}

interface CorrectionsActions {
    fun editReport(uri: String, category: String, text: CorrectionText)
    fun submit(uri: String)
    /** Removes a sent report and its receipt from the app. */
    fun forget(uri: String)
    fun editReceipt(place: String, receipt: String)
    fun check(place: String)
    fun editFollowUp(id: String, text: CorrectionText)
    /** Answers with the receipt checked at [place], or as the signed-in member when there is none. */
    fun respond(correction: Correction, place: String?)
    fun load(page: Int)
}

/** Holds private text and receipts in memory only. Nothing here is saved or logged. */
class CorrectionsViewModel(
    private val api: CorrectionsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), CorrectionsActions {
    var state by mutableStateOf(CorrectionsState())
        private set

    override fun editReport(uri: String, category: String, text: CorrectionText) {
        val report = state.report(uri)
        if (!report.busy && !report.sent) set(uri, report.copy(category = category, text = text, message = null))
    }

    override fun submit(uri: String) {
        val report = state.report(uri)
        if (report.busy || report.sent || !report.text.complete) return
        // One receipt for this report until the server gives a clear answer.
        val retry = report.receipt != null
        val receipt = report.receipt ?: newReceipt()
        set(uri, report.copy(receipt = receipt, busy = true, message = null))
        viewModelScope.launch {
            val answered = try {
                withContext(io) { api.submit(receipt, uri, report.category, report.text) }
                state.report(uri).copy(sent = true, message = null)
            } catch (failure: MemberFailure) {
                if (failure.code == "SUBMISSION_CONFLICT") {
                    // The words were changed after a try whose answer was lost: the first ones arrived.
                    state.report(uri).copy(sent = true, message = R.string.corrections_conflict)
                } else {
                    // A refusal stored nothing, unless an earlier try had already been lost on the way back.
                    val refused = failure.status in 400..499
                    state.report(uri).copy(receipt = receipt.takeIf { retry || !refused },
                        message = correctionFailureText(failure))
                }
            }
            set(uri, answered.copy(busy = false))
            answered.receipt?.let { setLookup(uri, Lookup(it)) }
        }
    }

    override fun forget(uri: String) {
        state = state.copy(reports = state.reports - uri, lookups = state.lookups - uri)
    }

    override fun editReceipt(place: String, receipt: String) {
        if (!state.lookup(place).busy) setLookup(place, Lookup(receipt))
    }

    override fun check(place: String) {
        val lookup = state.lookup(place)
        if (lookup.busy || !isReceipt(lookup.receipt)) return
        setLookup(place, lookup.copy(busy = true, message = null))
        viewModelScope.launch {
            val checked = try {
                lookup.copy(correction = withContext(io) { api.status(lookup.receipt.trim()) }, message = null)
            } catch (failure: MemberFailure) {
                // Offline keeps what was shown.
                lookup.copy(correction = lookup.correction.takeIf { failure.code == "OFFLINE" },
                    message = correctionFailureText(failure))
            }
            setLookup(place, checked.copy(busy = false))
        }
    }

    override fun editFollowUp(id: String, text: CorrectionText) {
        if (!state.followUp(id).busy) setFollowUp(id, FollowUp(text))
    }

    override fun respond(correction: Correction, place: String?) {
        val followUp = state.followUp(correction.id)
        if (followUp.busy || !followUp.text.complete) return
        val receipt = place?.let { state.lookup(it).receipt.trim() }
        setFollowUp(correction.id, followUp.copy(busy = true, message = null))
        viewModelScope.launch {
            val answered = try {
                withContext(io) { api.respond(receipt, correction, followUp.text) }
                FollowUp(message = R.string.corrections_followup_sent)
            } catch (failure: MemberFailure) {
                followUp.copy(message = when {
                    failure.code == "CORRECTION_CHANGED" -> R.string.corrections_changed
                    failure.status in 400..499 -> correctionFailureText(failure)
                    else -> R.string.corrections_followup_unanswered
                })
            }
            setFollowUp(correction.id, answered.copy(busy = false))
            // Show what the server has now. After no answer there is nothing to ask yet.
            if (answered.message == R.string.corrections_followup_unanswered) return@launch
            if (place != null) check(place) else load(state.mine.page)
        }
    }

    override fun load(page: Int) {
        val mine = state.mine
        if (mine.busy) return
        state = state.copy(mine = mine.copy(busy = true, failure = null))
        viewModelScope.launch {
            state = state.copy(mine = try {
                val loaded = withContext(io) { api.mine(page) }
                MyReports(loaded.items, loaded.page, loaded.hasNext)
            } catch (failure: MemberFailure) {
                // Offline keeps what was shown.
                (if (failure.code == "OFFLINE") mine else MyReports())
                    .copy(busy = false, failure = correctionFailureText(failure))
            })
        }
    }

    private fun set(uri: String, report: Report) { state = state.copy(reports = state.reports + (uri to report)) }
    private fun setLookup(place: String, lookup: Lookup) { state = state.copy(lookups = state.lookups + (place to lookup)) }
    private fun setFollowUp(id: String, followUp: FollowUp) {
        state = state.copy(followUps = state.followUps + (id to followUp))
    }
}

@StringRes
internal fun correctionFailureText(failure: MemberFailure): Int = if (failure.status == 429) R.string.corrections_rate_limited
    else when (failure.code) {
        "RECEIPT_NOT_FOUND" -> R.string.corrections_receipt_unavailable
        "RESOURCE_NOT_FOUND" -> R.string.corrections_listing_unavailable
        "INVALID_CORRECTION" -> R.string.corrections_invalid
        "CORRECTIONS_UNAVAILABLE" -> R.string.corrections_unavailable
        else -> memberFailureText(failure.code)
    }
