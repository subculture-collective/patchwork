package org.example.patchwork.shell.ownlistings

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.posting.refused
import org.example.patchwork.shell.posting.settlesPublishing

enum class OwnTask { ADD, EDIT, DELETE }

enum class OwnDone { PUBLISHED, SAVED, DELETED }

/** One listing being added, edited or deleted, or nothing when [task] is null. */
data class OwnListingState(
    val task: OwnTask? = null,
    val uri: String? = null,
    /** What the listing held when it was read, which a save has to name. */
    val current: OwnListing? = null,
    /** What the form started with. Leaving with anything else is asked about. */
    val initial: OwnDraft = emptyMap(),
    val draft: OwnDraft = emptyMap(),
    /** What is published now, once a save has found that the listing changed. */
    val published: OwnDraft? = null,
    /** The position shown was taken from the area that had been searched. */
    val fromSearch: Boolean = false,
    /** Set by the first press of the button, after which the fields say what is wrong. */
    val checked: Boolean = false,
    val busy: Boolean = false,
    /** A change is on its way and has not been answered. */
    val sending: Boolean = false,
    /** Nothing more can be sent from this form. */
    val stuck: Boolean = false,
    /** A change was sent and no answer settled it, so it may have been made. */
    val unconfirmed: Boolean = false,
    val asking: Boolean = false,
    val done: OwnDone? = null,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null,
    /** Listings deleted here, which their pages may still be showing. */
    val removed: Set<String> = emptySet()
) {
    val dirty: Boolean get() = task != OwnTask.DELETE && done == null && draft != initial
    val problems: Map<OwnField, OwnProblem> get() = if (checked) listingProblems(draft) else emptyMap()

    // Unsaved text has no place in a log.
    override fun toString() = "OwnListingState(redacted)"
}

interface OwnListingActions {
    /** Opens a new form. The ZIP or county that was searched, if any, gives it a position to start from. */
    fun add(postalCode: String, countyId: String)
    fun edit(uri: String)
    /** Asks whether to delete. Nothing is sent until [confirmDelete]. */
    fun remove(uri: String)
    fun retry()
    fun change(field: OwnField, value: String)
    fun submit()
    fun confirmDelete()
    fun close()
    fun discard()
    fun keepEditing()
}

/** Holds unsaved text, so it lives with the signed-in member and is never saved on the phone. */
class OwnListingViewModel(
    private val api: OwnListingsApi,
    private val geography: () -> PublicGeography,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Instant = Instant::now
) : ViewModel(scope), OwnListingActions {
    var state by mutableStateOf(OwnListingState())
        private set

    /** A retry of the same change quotes the same key and the same time, so the server applies it once. */
    private class Attempt(val key: String, val at: String)

    // The server names the record after the key, so a try that may have gone through cannot create a second one.
    private var publishing: Attempt? = null
    private var saving: Pair<String, Attempt>? = null
    private var deleting: Pair<String, Attempt>? = null
    private var job: Job? = null
    private var prefill: Job? = null

    private fun attempt() = Attempt(UUID.randomUUID().toString(), now().toString())

    override fun add(postalCode: String, countyId: String) {
        if (state.task != null) return
        state = OwnListingState(task = OwnTask.ADD, initial = blankDraft(), draft = blankDraft(), removed = state.removed)
        if (postalCode.isEmpty() && countyId.isEmpty()) return
        // The middle of the searched area, never where the phone is.
        prefill = viewModelScope.launch {
            val area = withContext(io) { runCatching { geography().selected(postalCode, countyId) }.getOrNull() }
                ?: return@launch
            val empty = state.draft[OwnField.LATITUDE].orEmpty().isEmpty() &&
                state.draft[OwnField.LONGITUDE].orEmpty().isEmpty()
            if (state.task != OwnTask.ADD || !empty) return@launch
            val point = mapOf(OwnField.LATITUDE to fieldText(approximate(area.latitude)),
                OwnField.LONGITUDE to fieldText(approximate(area.longitude)))
            state = state.copy(draft = state.draft + point, initial = state.initial + point, fromSearch = true)
        }
    }

    override fun edit(uri: String) {
        if (state.task != null) return
        state = OwnListingState(task = OwnTask.EDIT, uri = uri, removed = state.removed)
        retry()
    }

    override fun remove(uri: String) {
        if (state.task != null) return
        state = OwnListingState(task = OwnTask.DELETE, uri = uri, removed = state.removed)
    }

    /** Reads the listing to edit. The directory's copy is not enough: it may be older. */
    override fun retry() {
        val uri = state.uri ?: return
        if (state.task != OwnTask.EDIT || state.current != null || state.stuck) return
        state = state.copy(loadFailure = null)
        work {
            state = try {
                val listing = withContext(io) { api.read(uri) }
                val draft = listing.draft
                if (draft == null) state.copy(stuck = true, notice = R.string.own_listings_unknown)
                else state.copy(current = listing, initial = draft, draft = draft)
            } catch (failure: MemberFailure) {
                state.copy(loadFailure = ownLoadText(failure.code))
            }
        }
    }

    override fun change(field: OwnField, value: String) {
        if (state.task == null || state.sending || state.done != null) return
        state = state.copy(draft = state.draft + (field to value), notice = state.notice.takeIf { state.stuck })
    }

    override fun submit() {
        if (state.busy || state.stuck || state.done != null) return
        if (state.task == OwnTask.EDIT && state.current == null) return
        if (state.task != OwnTask.ADD && state.task != OwnTask.EDIT) return
        if (listingProblems(state.draft).isNotEmpty()) {
            state = state.copy(checked = true, notice = R.string.own_listings_check)
            return
        }
        if (state.task == OwnTask.ADD) publish() else save()
    }

    private fun publish() {
        val attempt = publishing ?: attempt().also { publishing = it }
        val record = listingRecord(state.draft, attempt.at, null)
        send {
            state = try {
                withContext(io) { api.publish(record, attempt.key) }
                state.copy(done = OwnDone.PUBLISHED)
            } catch (failure: MemberFailure) {
                // An earlier try went through, and this one changed what was to be published.
                if (failure.code == "IDEMPOTENCY_KEY_REUSED")
                    state.copy(stuck = true, unconfirmed = false, notice = R.string.own_listings_already_published)
                else if (failure.settlesPublishing(retry = state.unconfirmed)) {
                    // A new key next time: the server keeps a listing hidden at an address its safety check held.
                    publishing = null
                    state.copy(unconfirmed = false, notice = ownFailureText(failure.code))
                } else unsent(failure)
            }
        }
    }

    private fun save() {
        val current = state.current ?: return
        val change = current.cid + state.draft.mapValues { it.value.trimmed() }
        val attempt = saving?.takeIf { it.first == change }?.second ?: attempt().also { saving = change to it }
        val record = listingRecord(state.draft, attempt.at, current.record)
        send {
            try {
                withContext(io) { api.save(current, record, attempt.key) }
                state = state.copy(done = OwnDone.SAVED)
            } catch (failure: MemberFailure) {
                when (failure.code) {
                    "REVISION_CONFLICT" -> takeChanges(current.uri)
                    "NOT_FOUND" -> state = state.copy(stuck = true, notice = R.string.own_listings_gone)
                    else -> state = unsent(failure)
                }
            }
        }
    }

    /**
     * The listing changed after it was read. A field the person left alone takes what is published now, so that
     * saving again does not undo someone else's change. Their own fields stay, beside what is published.
     */
    private suspend fun takeChanges(uri: String) {
        state = try {
            val latest = withContext(io) { api.read(uri) }
            val published = latest.draft
            if (published == null) state.copy(stuck = true, notice = R.string.own_listings_unknown)
            else {
                val changed = state.draft != state.initial
                val draft = OwnField.entries.associateWith { field ->
                    if (state.draft[field] == state.initial[field]) published.getValue(field)
                    else state.draft.getValue(field)
                }
                // Everything the person changed is already published, as after a save whose answer was lost.
                if (changed && draft == published) state.copy(done = OwnDone.SAVED)
                else state.copy(current = latest, initial = published, draft = draft, published = published,
                    unconfirmed = false, notice = R.string.own_listings_conflict)
            }
        } catch (failure: MemberFailure) {
            // The next save is refused the same way and reads it again.
            state.copy(notice = ownLoadText(failure.code))
        }
    }

    override fun confirmDelete() {
        val uri = state.uri ?: return
        if (state.task != OwnTask.DELETE || state.busy || state.done != null) return
        send {
            var sent = false
            state = try {
                val current = withContext(io) { api.read(uri) }
                val attempt = deleting?.takeIf { it.first == current.cid }?.second
                    ?: attempt().also { deleting = current.cid to it }
                sent = true
                withContext(io) { api.delete(current, attempt.key) }
                deleted(uri)
            } catch (failure: MemberFailure) {
                when (failure.code) {
                    // Gone already, which is also how a delete whose answer was lost looks.
                    "NOT_FOUND" -> deleted(uri)
                    "REVISION_CONFLICT" -> state.copy(notice = R.string.own_listings_delete_changed)
                    else -> state.copy(unconfirmed = state.unconfirmed || (sent && !failure.refused),
                        notice = ownFailureText(failure.code))
                }
            }
        }
    }

    private fun deleted(uri: String) = state.copy(done = OwnDone.DELETED, removed = state.removed + uri)

    /** A publish or a save that was not confirmed. Without a refusal it may have gone through. */
    private fun unsent(failure: MemberFailure) =
        state.copy(unconfirmed = state.unconfirmed || !failure.refused, notice = ownFailureText(failure.code))

    override fun close() {
        // A change that has been sent is answered before the form can be left.
        if (state.sending) return
        if (state.dirty) state = state.copy(asking = true) else leave()
    }

    override fun discard() { if (state.asking) leave() }

    override fun keepEditing() { state = state.copy(asking = false) }

    private fun leave() {
        job?.cancel()
        prefill?.cancel()
        publishing = null
        saving = null
        deleting = null
        state = OwnListingState(removed = state.removed)
    }

    private fun send(block: suspend () -> Unit) = work(sending = true, block)

    /** Runs one thing at a time, so a second tap sends nothing. */
    private fun work(sending: Boolean = false, block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, sending = sending, notice = null)
        job = viewModelScope.launch {
            block()
            state = state.copy(busy = false, sending = false)
        }
    }
}

/** Why the server did not publish, save or delete, in the app's words. */
@StringRes
internal fun ownFailureText(code: String): Int = when (code) {
    "SENSITIVE_DATA_REVIEW" -> R.string.own_listings_refused_private
    "EMERGENCY_INTENT_REVIEW" -> R.string.own_listings_refused_emergency
    "US_LOCATION_REQUIRED" -> R.string.own_listings_refused_outside_us
    "CONTENT_REVIEW_REQUIRED", "SUBMISSION_TOO_LONG", "SUBMISSION_INVALID", "PRIVATE_ATTACHMENT_REQUIRED",
    "APPROXIMATE_LOCATION_REQUIRED" -> R.string.own_listings_refused_review
    "SUBMISSION_SAFETY_UNAVAILABLE" -> R.string.own_listings_refused_safety_down
    "INVALID_COMMAND", "INVALID_RECORD" -> R.string.own_listings_refused_invalid
    "UNAUTHORIZED" -> R.string.own_listings_not_allowed
    "PDS_UNAVAILABLE" -> R.string.own_listings_server_down
    else -> memberFailureText(code)
}

@StringRes
internal fun ownLoadText(code: String): Int = when (code) {
    "NOT_FOUND" -> R.string.own_listings_gone
    "UNAUTHORIZED" -> R.string.own_listings_not_allowed
    "PDS_UNAVAILABLE" -> R.string.own_listings_server_down
    else -> memberFailureText(code).takeUnless { it == R.string.member_failed } ?: R.string.own_listings_load_failed
}
