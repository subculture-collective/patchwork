package org.example.patchwork.shell.listingreview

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
import org.example.patchwork.shell.listingeditor.ListingField
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.moderation.DeviceLock
import org.example.patchwork.shell.moderation.UnlockGate
import org.example.patchwork.shell.moderation.UnlockProblem
import org.example.patchwork.shell.moderation.code
import org.example.patchwork.shell.moderation.unclear

enum class Part { CORRECTIONS, CLAIMS, SERVICES, SOURCES, APPLICATIONS, APPEALS, ADDRESSES }
/** The lists of each of the two screens. */
val listingParts = listOf(Part.CORRECTIONS, Part.CLAIMS, Part.SERVICES, Part.SOURCES)
val evidenceParts = listOf(Part.APPLICATIONS, Part.APPEALS, Part.ADDRESSES)

/**
 * After CHANGED nothing of this person was recorded. After UNSURE the app cannot find out.
 * HELD means that an address was set aside instead of approved.
 * NOT_YET means that the item is as it was after a lost answer, so the decision can be made again.
 */
enum class ReviewNotice { CHANGED, UNSURE, UNANSWERED, NOT_YET, HELD, REFUSED, NO_SCREEN_LOCK, NOT_UNLOCKED }

/** The server found that the item is not as this person saw it. */
private val changedCodes = setOf("CORRECTION_CHANGED", "CLAIM_STATE_CONFLICT", "DIRECTORY_ASSERTION_CHANGED",
    "REFRESH_CANDIDATE_CHANGED", "REFRESH_CANDIDATE_NOT_APPLICABLE", "VERIFICATION_APPLICATION_CHANGED",
    "VERIFICATION_DECISION_CONFLICT", "VERIFICATION_RENEWAL_CONFLICT", "EXACT_ADDRESS_REQUEST_CHANGED", "ATTACHMENT_CHANGED")
/** The change is still waiting, but the listing or the source is not as it was when they were compared. */
private val outdatedCodes = setOf("REFRESH_RESOURCE_MISSING", "REFRESH_CONTACT_SCOPE_CHANGED", "REFRESH_EVIDENCE_MISMATCH",
    "REFRESH_OWNERSHIP_CONFLICT", "REFRESH_REVISION_CONFLICT", "REFRESH_PROFILE_CONFLICT", "REFRESH_CORRECTION_CONFLICT",
    "REFRESH_CONTACT_CONFLICT")
/** Refusals the server makes only after it found the item as it was seen, so no earlier attempt was recorded. */
private val untouchedCodes = setOf("RESOURCE_REVISION_CONFLICT", "DIRECTORY_DECISION_NOT_ALLOWED", "ORGANIZATION_MANAGER_REQUIRED",
    "ORGANIZATION_VERIFICATION_REQUIRED", "RESOURCE_ALREADY_CLAIMED", "CONFIDENTIAL_EXACT_ADDRESS_FORBIDDEN") + outdatedCodes
private val missingCodes = setOf("CORRECTION_NOT_FOUND", "CLAIM_NOT_FOUND", "DIRECTORY_ASSERTION_NOT_FOUND", "REFRESH_CANDIDATE_NOT_FOUND",
    "VERIFICATION_APPLICATION_NOT_FOUND", "VERIFICATION_APPEAL_NOT_FOUND", "EXACT_ADDRESS_REQUEST_NOT_FOUND", "ATTACHMENT_NOT_FOUND")
/** Every other 403 means that this person may not be here. */
private val refusedDecisions = setOf("INDEPENDENT_REVIEW_REQUIRED", "ORGANIZATION_MANAGER_REQUIRED")

/** A list and where the reader is in it. [place] is the item that was opened last, and [recorded] says a decision about it is in. */
data class Rows(val loading: Boolean = false, val items: List<Item>? = null, val failure: String? = null, val page: Int = 1,
    val hasNext: Boolean = false, val cursor: String? = null, val place: Int? = null, val recorded: Boolean = false)

/**
 * The open item. [gone] means that it left the list. While [unanswered] is set no other decision can be made.
 * [doubt] stays after that, because the lost decision may still arrive at the server.
 * [recorded] says that a decision about a file of this application is in.
 */
data class OpenItem(val item: Item, val gone: Boolean = false, val loading: Boolean = false, val failure: String? = null,
    val choice: Choice? = null, val reason: String = "", val change: Change = Change(), val asking: Boolean = false,
    val sending: Boolean = false, val unanswered: Decision? = null, val doubt: Boolean = false, val notice: ReviewNotice? = null, val refusal: String? = null,
    val recorded: Boolean = false) {
    override fun toString() = "OpenItem(redacted)"

    /** True when [item] is what the server said last. */
    val ready get() = !gone && !loading && failure == null && !sending && unanswered == null
    val complete get() = choice != null && (choice == SourceChoice.APPLY || reason.trimmed().length in item.reasonLength) &&
        (choice != CorrectionChoice.APPLY || change.complete(item as CorrectionItem))
}

/** [under] is the application that waits, with what was typed, while one of its files is [open]. */
data class ReviewState(val denied: Boolean = false, val part: Part = Part.CORRECTIONS, val decided: Boolean = false,
    val list: Rows = Rows(), val service: ServiceItem? = null, val facts: Rows = Rows(), val open: OpenItem? = null,
    val under: OpenItem? = null) {
    override fun toString() = "ReviewState(redacted)"

    /** The list on the screen, or the one behind the open item. */
    val rows get() = if (service != null) facts else list
}

/** Everything here stays in memory, for the member who is signed in and only while the screen is open. */
class ListingReviewViewModel(private val did: String, private val api: ListingReviewApi, scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO, private val gate: UnlockGate = UnlockGate(),
    private val first: Part = Part.CORRECTIONS, private val clock: () -> Instant = Instant::now) : ViewModel(scope) {
    var state by mutableStateOf(ReviewState(part = first))
        private set

    // An answer counts only for the screen that asked for it.
    private var listing = 0
    private var looking = 0

    fun start() { if (state.rows.items == null && !state.rows.loading && !state.denied) load() }

    fun show(part: Part) { state = ReviewState(part = part); load() }
    fun showDecided(decided: Boolean) { state = ReviewState(part = state.part, decided = decided); load() }
    fun refresh() { rows { copy(place = null, recorded = false) }; load() }
    /** Another page, from its first row. */
    fun turn(page: Int) { rows { copy(place = 0, recorded = false) }; load(page = page) }
    fun more() { load(after = state.rows.cursor ?: return) }

    /** Reads the list again as far as it was read before, or what follows [after]. */
    private fun load(page: Int = state.rows.page, after: String? = null) {
        val own = ++listing
        val (part, decided, before) = Triple(state.part, state.decided, state.rows.items.orEmpty())
        val service = state.service
        rows { copy(loading = true, failure = null) }
        viewModelScope.launch {
            val answer = runCatching {
                withContext(io) {
                    when {
                        service != null -> api.evidence(service.id)
                        part == Part.CLAIMS -> api.claims()
                        // The last page can have been emptied by the decisions made on it.
                        part == Part.CORRECTIONS -> api.corrections(page).let { if (it.items.isEmpty() && page > 1) api.corrections(page - 1) else it }
                        part == Part.SOURCES -> api.sources(decided, page).let {
                            if (it.items.isEmpty() && page > 1) api.sources(decided, page - 1) else it
                        }
                        part == Part.APPLICATIONS -> api.applications()
                        part == Part.APPEALS -> api.appeals()
                        part == Part.ADDRESSES -> api.addresses()
                        else -> services(decided, if (after == null) emptyList() else before, after, if (after == null) before.size else before.size + 1)
                    }
                }
            }
            if (own != listing) return@launch
            if (refusesAccess(answer.exceptionOrNull())) return@launch deny()
            answer.onSuccess { found ->
                rows { copy(loading = false, items = found.items, page = found.page, hasNext = found.hasNext, cursor = found.cursor) }
            }.onFailure { rows { copy(loading = false, failure = it.code()) } }
        }
    }

    private fun services(decided: Boolean, start: List<Item>, after: String?, atLeast: Int): Page<Item> {
        var (items, cursor) = start to after
        do {
            val page = api.services(decided, cursor)
            items = (items + page.items).distinctBy { it.id }
            cursor = page.cursor.takeIf { page.items.isNotEmpty() }
        } while (cursor != null && items.size < atLeast)
        return Page(items, cursor = cursor)
    }

    fun open(item: Item) {
        gate.cancel()
        rows { copy(place = items.orEmpty().indexOfFirst { it.id == item.id }.takeIf { it >= 0 }, recorded = false) }
        if (item is ServiceItem) {
            state = state.copy(service = item, facts = Rows())
            return load()
        }
        // An answer for the list would change it while it cannot be seen.
        listing++
        rows { copy(loading = false) }
        state = state.copy(open = OpenItem(item, change = started(item)))
        look()
    }

    /** The facts about a service of the open listing. Closing them leads back to the list the listing was opened from. */
    fun inspect(service: ServiceItem) {
        if (state.open?.sending == true) return
        gate.cancel()
        looking++
        state = state.copy(open = null, service = service, facts = Rows())
        load()
    }

    /** One file of the open application. Closing it leads back there. */
    fun review(file: FileItem) {
        val open = state.open ?: return
        if (!open.ready || open.asking || state.under != null) return
        gate.cancel()
        state = state.copy(open = OpenItem(file), under = open.copy(notice = null, refusal = null, recorded = false))
        look()
    }

    private fun started(item: Item) = Change(values = (item as? CorrectionItem)?.changes.orEmpty())

    /** Back to the list, read again because the item may have changed. */
    fun close() {
        gate.cancel()
        when {
            state.under != null -> {
                state = state.copy(open = state.under, under = null)
                return look()
            }
            state.open != null -> { looking++; state = state.copy(open = null) }
            state.service != null -> state = state.copy(service = null, facts = Rows())
            else -> return
        }
        load()
    }

    fun choose(choice: Choice?) = write { copy(choice = choice) }
    fun edit(reason: String) = write { copy(reason = reason) }
    fun editField(field: ListingField) = write { copy(change = change.copy(field = field)) }
    fun editValue(field: ListingField, value: String) = write { copy(change = change.copy(values = change.values + (field to value))) }
    fun editSource(source: String) = write { copy(change = change.copy(source = source)) }

    private fun write(edit: OpenItem.() -> OpenItem) = change { if (sending || asking || unanswered != null) this else edit() }

    /** The listing as it is published now. A correction is applied to exactly that version. */
    fun loadListing() {
        val open = state.open ?: return
        val item = open.item as? CorrectionItem ?: return
        if (!open.ready || open.change.loading) return
        val own = looking
        change { copy(change = change.copy(listing = null, loading = true, failure = null)) }
        viewModelScope.launch {
            val answer = runCatching { withContext(io) { api.listing(item.listing) } }
            if (own != looking) return@launch
            change { copy(change = change.copy(listing = answer.getOrNull(), loading = false, failure = answer.exceptionOrNull()?.code())) }
        }
    }

    private fun OpenItem.possible() = ready && complete && choice in item.choices(did, clock())

    fun ask() = change { if (possible()) copy(asking = true, notice = null, refusal = null, recorded = false) else this }

    fun cancel() {
        if (state.open?.sending == true) return
        gate.cancel()
        change { copy(asking = false) }
    }

    /** Sends the decision the person has just confirmed. */
    fun confirm(lock: DeviceLock) {
        val open = state.open ?: return
        if (open.asking && open.possible()) unlockAndSend(Decision(open.item, open.choice!!, open.reason, open.change), lock)
    }

    /** Sends the same decision again, because its answer was lost. The server records it at most once. */
    fun sendAgain(lock: DeviceLock) {
        val open = state.open ?: return
        if (!open.sending && !open.loading) unlockAndSend(open.unanswered ?: return, lock)
    }

    private fun unlockAndSend(decision: Decision, lock: DeviceLock) {
        gate.pass(lock, { problem ->
            change { copy(asking = false, notice = if (problem == UnlockProblem.NO_SCREEN_LOCK) ReviewNotice.NO_SCREEN_LOCK else ReviewNotice.NOT_UNLOCKED) }
        }) { send(decision) }
    }

    private fun send(decision: Decision) {
        val own = ++looking
        val again = state.open?.run { unanswered != null || doubt } == true
        change { copy(sending = true, loading = false, notice = null, refusal = null, change = change.copy(loading = false)) }
        viewModelScope.launch {
            val failure = runCatching { withContext(io) { api.decide(decision) } }.exceptionOrNull()
            if (own != looking) return@launch
            if (refusesAccess(failure)) return@launch deny()
            if (failure == null) return@launch finish()
            val code = failure.code()
            if (code == ListingReviewApi.ADDRESS_HELD) {
                change { copy(sending = false, unanswered = null, doubt = false, choice = null, notice = ReviewNotice.HELD) }
                return@launch look(changed = ReviewNotice.HELD)
            }
            change { copy(sending = false, asking = false) }
            when {
                code in changedCodes && again -> look(decision)
                code in changedCodes -> { change { copy(notice = ReviewNotice.CHANGED) }; look() }
                // A refusal of the second attempt says nothing about the first.
                (failure.unclear() && code != PAUSED) || (again && code !in untouchedCodes) ->
                    change { copy(unanswered = decision, notice = ReviewNotice.UNANSWERED) }
                else -> {
                    change { copy(unanswered = null, notice = ReviewNotice.REFUSED, refusal = code) }
                    // What the decision was about has to be read again before the next one.
                    if (code == "RESOURCE_REVISION_CONFLICT") change { copy(change = change.copy(listing = null)) }
                    if (code in outdatedCodes) change { copy(choice = null) }
                    if (code == "DIRECTORY_DECISION_NOT_ALLOWED" || code in missingCodes || code in outdatedCodes) look()
                }
            }
        }
    }

    /** The decision is recorded: back to the list, at the same place. */
    private fun finish() {
        if (state.under != null) state = state.copy(under = state.under?.copy(recorded = true)) else rows { copy(recorded = true) }
        close()
    }

    /** Reads the item again, and settles a decision whose answer was lost. */
    fun lookAgain() {
        val open = state.open ?: return
        if (!open.sending) look(open.unanswered)
    }

    private fun look(lost: Decision? = null, changed: ReviewNotice = ReviewNotice.CHANGED) {
        gate.cancel()
        val own = ++looking
        val seen = state.open?.item ?: return
        val (service, page) = state.service to state.list.page
        val decided = state.decided
        change { copy(loading = true, asking = false, failure = null, change = change.copy(loading = false)) }
        viewModelScope.launch {
            val answer = runCatching {
                withContext(io) {
                    when (seen) {
                        is CorrectionItem -> api.correction(seen.id, page)
                        is ClaimItem -> api.claims().items.find { it.id == seen.id }
                        is SourceItem -> api.source(seen, decided, page)
                        is ApplicationItem -> api.applications().items.find { it.id == seen.id }
                        is AppealItem -> api.appeals().items.find { it.id == seen.id }
                        is AddressItem -> api.address(seen.id)
                        is FileItem -> api.applications().items.find { it.id == seen.application }
                            ?.evidence?.firstNotNullOfOrNull { evidence -> evidence.file?.takeIf { it.id == seen.id } }
                        else -> api.evidence(service!!.id).items.find { it.id == seen.id }
                    }
                }
            }
            if (own != looking) return@launch
            if (refusesAccess(answer.exceptionOrNull())) return@launch deny()
            answer.onFailure { change { copy(loading = false, failure = it.code()) } }
            answer.onSuccess { found ->
                val outcome = lost?.outcome(found, did)
                if (outcome == Outcome.RECORDED) return@launch finish()
                change {
                    val now = copy(item = found ?: (item as? AddressItem)?.copy(address = null) ?: item, gone = found == null, loading = false)
                    when {
                        found != null && found.version == seen.version ->
                            if (lost == null) now else now.copy(unanswered = null, doubt = true, notice = ReviewNotice.NOT_YET)
                        // It is no longer in the list. That alone does not say anything about a decision.
                        found == null && lost == null -> now.copy(choice = null)
                        else -> now.copy(unanswered = null, doubt = false, choice = null, refusal = null, change = started(found ?: item),
                            notice = if (outcome == Outcome.UNSURE || doubt) ReviewNotice.UNSURE else changed)
                    }
                }
            }
        }
    }

    private fun change(edit: OpenItem.() -> OpenItem) { state = state.copy(open = state.open?.edit()) }

    private fun rows(edit: Rows.() -> Rows) {
        state = if (state.service != null) state.copy(facts = state.facts.edit()) else state.copy(list = state.list.edit())
    }

    private fun refusesAccess(failure: Throwable?) =
        (failure as? MemberFailure)?.let { it.status == 403 && it.code !in refusedDecisions } == true

    /** The server says this person may not be here, so nothing it showed them stays. */
    fun deny() {
        leave()
        state = ReviewState(denied = true, part = first)
    }

    /** The screen closed. What it showed and what was typed go; answers still on their way do nothing. */
    fun leave() {
        gate.cancel()
        listing++
        looking++
        state = ReviewState(part = first)
    }

    override fun onCleared() = leave()

    private companion object { const val PAUSED = "MAINTENANCE_MODE_ACTIVE" }
}
