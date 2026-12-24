package org.example.patchwork.shell.listingeditor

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

/** What would lose the person's text, and so is asked about first. */
enum class Discard { CLOSE, RELOAD }

/** The editor, open on [uri] or closed. */
data class ListingEditorState(
    val uri: String? = null,
    /** What the form was filled from. Nothing until the listing has been read. */
    val original: ListingVersion? = null,
    val draft: Map<ListingField, String> = emptyMap(),
    /** The service details on the form. Nothing when they cannot be edited here, and then none are sent. */
    val services: ServicesDraft? = null,
    /** For each service both sides changed, whether the form's version is kept. */
    val choices: Map<String, Boolean> = emptyMap(),
    /** The listing changed after it was read. [published] is what it says now, once that has been read. */
    val conflict: Boolean = false,
    val published: ListingVersion? = null,
    val asking: Discard? = null,
    val busy: Boolean = false,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null,
    /** A listing saved here that its page has not read again. */
    val savedUri: String? = null
) {
    val servicesChanged: Boolean get() = original != null && services != original.services
    val dirty: Boolean get() = original != null && (draft != original.details || servicesChanged)
    val serviceProblems: List<ServiceProblem>
        get() = original?.let { services?.problems(it.profile) }.orEmpty()
    val canSave: Boolean get() = !busy && !conflict && dirty && serviceProblems.isEmpty() &&
        ListingField.entries.all { it.problem(draft[it].orEmpty()) == null }

    /** The form's service changes over the published version, once it has been read after a conflict. */
    val rebased: Rebase?
        get() = if (!conflict || !servicesChanged) null
            else published?.let { now -> services?.let { rebase(original?.profile, it, now.profile, choices) } }
    /** Every service both sides changed has to be chosen, and the steward's text is never dropped unasked. */
    val canKeep: Boolean
        get() = !busy && published != null &&
            (!servicesChanged || rebased?.clashes?.all { it.id in choices } == true)

    override fun toString() = "ListingEditorState(redacted)"
}

interface ListingEditorActions {
    fun retry()
    fun edit(field: ListingField, value: String)
    fun editServices(change: (ServicesDraft) -> ServicesDraft)
    /** Which version of a service both sides changed is kept. */
    fun choose(service: String, mine: Boolean)
    fun save()
    /** Reads what is published now, when that failed after a conflict. */
    fun compare()
    /** Carries the edited fields over to the published version, to be saved again. */
    fun keepChanges()
    /** Replaces the form with the published version. */
    fun reload()
    fun close()
    fun discard()
    fun keepEditing()
}

/** Holds unsaved text, so it lives with the signed-in member and is never saved on the phone. */
class ListingEditorViewModel(
    private val api: ListingEditorApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), ListingEditorActions {
    var state by mutableStateOf(ListingEditorState())
        private set

    // One key for each change until it is saved, so a retry is applied once.
    private val keys = mutableMapOf<Change, String>()
    private var job: Job? = null

    fun open(uri: String) {
        if (uri == state.uri) return
        leave()
        state = state.copy(uri = uri)
        retry()
    }

    /** True once after a save of [uri], so its page reads the listing again. */
    fun takeSaved(uri: String): Boolean {
        if (state.savedUri != uri) return false
        state = state.copy(savedUri = null)
        return true
    }

    override fun retry() {
        val uri = state.uri ?: return
        if (state.original == null) work { read(uri) }
    }

    override fun edit(field: ListingField, value: String) {
        if (state.busy) return
        state = state.copy(draft = state.draft + (field to value), notice = null)
    }

    override fun editServices(change: (ServicesDraft) -> ServicesDraft) {
        if (state.busy) return
        val services = state.services ?: return
        state = state.copy(services = change(services), notice = null)
    }

    override fun choose(service: String, mine: Boolean) {
        if (state.busy) return
        state = state.copy(choices = state.choices + (service to mine))
    }

    override fun save() {
        val uri = state.uri ?: return
        val original = state.original ?: return
        if (!state.canSave) return
        val details = state.draft.mapValues { it.value.trimmed() }
        // Left out unless the steward touched them, so the server keeps them as they are.
        val edited = state.services?.takeIf { state.servicesChanged }
        val key = keys.getOrPut(Change(uri, original.updatedAt, details, edited)) { UUID.randomUUID().toString() }
        val services = edited?.let { draft ->
            ServiceChange(draft.json(original.profile, original.source(details.getValue(ListingField.WEBSITE))),
                original.revision, draft.services.filter { it.reconfirm }.map { it.id })
        }
        work {
            try {
                withContext(io) { api.save(uri, original.updatedAt, details, key, services) }
                keys.clear()
                // The form is filled again from the server, so it shows what was published.
                state = state.copy(original = null, draft = emptyMap(), services = null, savedUri = uri,
                    notice = R.string.listing_editor_updated)
                read(uri)
            } catch (failure: MemberFailure) {
                if (failure.code == "RESOURCE_REVISION_CONFLICT") {
                    state = state.copy(conflict = true, published = null, choices = emptyMap())
                    readPublished(uri)
                } else state = state.copy(notice = listingSaveText(failure.code))
            }
        }
    }

    override fun compare() {
        val uri = state.uri ?: return
        if (state.conflict) work { readPublished(uri) }
    }

    override fun keepChanges() {
        val was = state.original ?: return
        val now = state.published ?: return
        if (!state.canKeep) return
        // A field the person left alone takes the published value, so saving does not undo someone else's change.
        val draft = ListingField.entries.associateWith { field ->
            if (state.draft[field] == was.details[field]) now.details.getValue(field) else state.draft.getValue(field)
        }
        val services = if (state.servicesChanged) state.rebased?.draft else now.services
        state = state.copy(original = now, draft = draft, services = services, choices = emptyMap(), conflict = false,
            published = null, notice = null)
    }

    override fun reload() {
        val now = state.published ?: return
        if (state.busy) return
        val lost = state.draft != now.details || (state.servicesChanged && state.services != now.services)
        if (lost) state = state.copy(asking = Discard.RELOAD) else takePublished()
    }

    override fun close() {
        // A change that has been sent is answered before the editor can be left.
        if (state.busy && state.original != null) return
        if (state.dirty) state = state.copy(asking = Discard.CLOSE) else leave()
    }

    override fun discard() {
        when (state.asking) {
            Discard.CLOSE -> leave()
            Discard.RELOAD -> takePublished()
            null -> Unit
        }
    }

    override fun keepEditing() { state = state.copy(asking = null) }

    private fun leave() {
        job?.cancel()
        keys.clear()
        state = ListingEditorState(savedUri = state.savedUri)
    }

    private fun takePublished() {
        val now = state.published ?: return
        state = state.copy(original = now, draft = now.details, services = now.services, choices = emptyMap(),
            conflict = false, published = null, asking = null, notice = null)
    }

    /** What a save would publish. A retry of the same change quotes the same key. */
    private data class Change(val uri: String, val updatedAt: String, val details: Map<ListingField, String>,
        val services: ServicesDraft?)

    /** Runs one thing at a time, so a second tap sends nothing. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        job = viewModelScope.launch {
            block()
            state = state.copy(busy = false)
        }
    }

    private suspend fun read(uri: String) {
        state = try {
            val version = withContext(io) { api.read(uri) }
            state.copy(original = version, draft = version.details, services = version.services, loadFailure = null)
        } catch (failure: MemberFailure) {
            state.copy(loadFailure = listingLoadText(failure.code))
        }
    }

    private suspend fun readPublished(uri: String) {
        state = try {
            state.copy(published = withContext(io) { api.read(uri) })
        } catch (failure: MemberFailure) {
            state.copy(notice = listingLoadText(failure.code))
        }
    }
}

@StringRes
internal fun listingSaveText(code: String): Int = when (code) {
    "APPROVED_CLAIM_REQUIRED" -> R.string.listing_editor_claim_required
    "ORGANIZATION_MANAGER_REQUIRED" -> R.string.listing_editor_manager_required
    "ORGANIZATION_VERIFICATION_REQUIRED" -> R.string.listing_editor_verification_required
    "PUBLIC_LISTING_NOT_FOUND" -> R.string.listing_editor_gone
    "INVALID_RECONFIRMATION" -> R.string.service_editor_reload_services
    // The server answers input it refuses with this, without naming a field.
    "INTERNAL_ERROR" -> R.string.listing_editor_rejected
    else -> memberFailureText(code)
}

@StringRes
internal fun listingLoadText(code: String): Int = when (code) {
    "NOT_FOUND" -> R.string.listing_editor_gone
    else -> memberFailureText(code).takeUnless { it == R.string.member_failed } ?: R.string.listing_editor_load_failed
}
