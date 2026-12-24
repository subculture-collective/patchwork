package org.example.patchwork.shell.verification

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
import kotlinx.coroutines.runInterruptible
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.posting.limit
import org.example.patchwork.shell.stewardship.StewardedResource
import org.example.patchwork.shell.stewardship.StewardshipApi
import org.example.patchwork.shell.stewardship.canListResources

// The server's limits (`verification-case-service.ts`).
const val LABEL_MAX = 160
const val ISSUER_MAX = 200
const val TEXT_MAX = 2000
const val STREET_MAX = 300
private const val DEGREES_MAX = 20

/** The application being written. Memory only. */
data class ApplicationDraft(val subject: Subject = Subject.VOLUNTEER, val scope: Scope = Scope(), val label: String = "",
    val issuer: String = "", val attachmentId: String? = null, val notes: String = "") {
    override fun toString() = "ApplicationDraft(redacted)"
}

data class VerificationState(
    val record: VerificationRecord? = null,
    val organizations: List<MyOrganization> = emptyList(),
    /** Listings by organization, read when an organization is chosen. */
    val resources: Map<String, List<StewardedResource>> = emptyMap(),
    val draft: ApplicationDraft = ApplicationDraft(),
    /** The application whose approval [draft] renews. */
    val renewing: String? = null,
    val appealing: String? = null,
    val appealReason: String = "",
    val addressScope: Scope = Scope(),
    val address: ExactAddress = ExactAddress(),
    val busy: Boolean = false,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null
) {
    override fun toString() = "VerificationState(redacted)"

    /** The listings the member may act for in the organization of [scope]. Null until they are loaded. */
    fun listings(scope: Scope, did: String): List<StewardedResource>? {
        val organization = organizations.find { it.id == scope.organizationId } ?: return null
        return resources[organization.id]?.filter { organization.canActFor(it, did) }
    }

    fun allows(subject: Subject, scope: Scope, did: String) = when (subject) {
        Subject.VOLUNTEER -> true
        Subject.ORGANIZATION -> organizations.any { it.id == scope.organizationId && it.canApplyFor(subject) }
        Subject.RESOURCE -> listings(scope, did).orEmpty().any { it.uri == scope.resourceUri }
    }
}

interface VerificationActions {
    fun reload()
    fun edit(draft: ApplicationDraft)
    fun apply()
    fun renew(item: Application)
    fun startAppeal(item: Application?)
    fun editAppeal(reason: String)
    fun appeal()
    fun chooseAddressScope(scope: Scope)
    fun editAddress(address: ExactAddress)
    fun requestAddress()
}

/** Cleared, with any request still running, on sign-out. */
class VerificationViewModel(
    private val did: String,
    private val api: VerificationApi,
    private val organizations: OrganizationsApi,
    private val stewardships: StewardshipApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), VerificationActions {
    var state by mutableStateOf(VerificationState())
        private set

    // One key for each form until the server answers it or its text changes, so a retry is applied once.
    private val keys = mutableMapOf<String, String>()

    override fun reload() = work { refresh() }

    override fun edit(draft: ApplicationDraft) {
        if (state.busy) return
        val before = state.draft
        val scope = if (draft.subject == before.subject) draft.scope.after(before.scope) else Scope()
        keys.remove(APPLICATION)
        state = state.copy(draft = draft.copy(scope = scope, label = draft.label.limit(LABEL_MAX), issuer = draft.issuer.limit(ISSUER_MAX),
            notes = draft.notes.limit(TEXT_MAX)))
        if (draft.subject != before.subject || scope != before.scope) {
            state = state.copy(renewing = null)
            loadListings()
        }
    }

    /** Takes a chosen file off the application when it is no longer one of the [ready] files. */
    fun filesChanged(ready: Set<String>) {
        val chosen = state.draft.attachmentId ?: return
        if (state.busy || chosen in ready) return
        keys.remove(APPLICATION)
        state = state.copy(draft = state.draft.copy(attachmentId = null), notice = R.string.verification_file_gone)
    }

    override fun apply() {
        val draft = state.draft
        if (draft.label.isBlank() || !state.allows(draft.subject, draft.scope, did)) return
        change(APPLICATION, { key ->
            api.apply(draft.subject, draft.scope, draft.label.trim(), draft.issuer.trim(), draft.attachmentId, draft.notes.trim(), key)
        }) { copy(draft = ApplicationDraft(draft.subject, draft.scope), renewing = null, notice = R.string.verification_submitted) }
    }

    override fun renew(item: Application) {
        val subject = item.subject ?: return
        if (state.busy || state.record?.canRenew(item) != true) return
        keys.remove(APPLICATION)
        val scope = when (subject) {
            Subject.VOLUNTEER -> Scope()
            Subject.ORGANIZATION -> Scope(item.organizationId)
            Subject.RESOURCE -> Scope(item.organizationId, item.subjectRef)
        }
        state = state.copy(draft = state.draft.copy(subject = subject, scope = scope), renewing = item.id, notice = null)
        loadListings()
    }

    override fun startAppeal(item: Application?) {
        if (state.busy) return
        state = state.copy(appealing = item?.id, appealReason = "")
    }

    override fun editAppeal(reason: String) {
        if (state.busy) return
        keys.remove(APPEAL + state.appealing)
        state = state.copy(appealReason = reason.limit(TEXT_MAX))
    }

    override fun appeal() {
        val record = state.record ?: return
        val item = record.applications.find { it.id == state.appealing }?.takeIf(record::canAppeal) ?: return
        val reason = state.appealReason.trim().ifEmpty { return }
        change(APPEAL + item.id, { api.appeal(item.id, reason, it) }) {
            copy(appealing = null, appealReason = "", notice = R.string.verification_appeal_submitted)
        }
    }

    override fun chooseAddressScope(scope: Scope) {
        if (state.busy) return
        keys.remove(ADDRESS)
        state = state.copy(addressScope = scope.after(state.addressScope))
        loadListings()
    }

    override fun editAddress(address: ExactAddress) {
        if (state.busy) return
        keys.remove(ADDRESS)
        state = state.copy(address = address.copy(street = address.street.limit(STREET_MAX),
            latitude = address.latitude.limit(DEGREES_MAX), longitude = address.longitude.limit(DEGREES_MAX)))
    }

    override fun requestAddress() {
        val scope = state.addressScope
        val address = state.address
        if (!address.complete || !state.allows(Subject.RESOURCE, scope, did)) return
        var status = ""
        change(ADDRESS, { status = api.requestAddress(scope, address, it) }) {
            copy(address = ExactAddress(), notice = when (status) {
                "quarantined" -> R.string.verification_address_quarantined
                "pending" -> R.string.verification_address_submitted
                else -> R.string.verification_address_received
            })
        }
    }

    /** Call when the person leaves the screen. A request that is on its way has its own copy. */
    fun forgetAddress() {
        keys.remove(ADDRESS)
        state = state.copy(address = ExactAddress())
    }

    /** A listing belongs to the organization it was chosen in. */
    private fun Scope.after(before: Scope) = if (organizationId == before.organizationId) this else Scope(organizationId)

    private fun change(name: String, request: (String) -> Unit, applied: VerificationState.() -> VerificationState) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        try {
            call { request(key) }
            keys.remove(name)
            state = state.applied()
        } catch (failure: MemberFailure) {
            if (failure.status in 400..499) keys.remove(name)
            state = state.copy(notice = verificationFailureText(failure.code))
            if (failure.code == "OFFLINE") return@work
        }
        // Whatever the server answered, what it has now is what counts.
        refresh()
    }

    private fun loadListings() {
        if (wanted().any { it !in state.resources }) work(keepNotice = true) { loading { listings() } }
    }

    /** The organizations whose listings are chosen from or named. The server refuses them to other roles. */
    private fun wanted(): Set<String> {
        val named = state.record?.run {
            applications.filter { it.subject == Subject.RESOURCE }.map { it.organizationId } + addresses.map { it.organizationId }
        }.orEmpty()
        val chosen = listOfNotNull(state.draft.scope.takeIf { state.draft.subject == Subject.RESOURCE }, state.addressScope)
        return (named + chosen.map { it.organizationId }).filter { id -> state.organizations.any { it.id == id && it.canListResources } }.toSet()
    }

    private suspend fun listings() {
        val wanted = wanted()
        val loaded = call { wanted.associateWith(stewardships::resources) }
        state = state.copy(resources = loaded, loadFailure = null)
    }

    private suspend fun refresh() = loading {
        val record = call { api.mine(did) }
        val mine = call { organizations.mine() }
        state = state.copy(record = record, organizations = mine, renewing = state.renewing?.takeIf { id ->
            record.applications.any { it.id == id && record.canRenew(it) } }, loadFailure = null)
        // An appeal that can no longer be made closes its form.
        if (record.applications.none { it.id == state.appealing && record.canAppeal(it) }) state = state.copy(appealing = null, appealReason = "")
        listings()
    }

    private suspend fun loading(read: suspend () -> Unit) {
        try { read() } catch (failure: MemberFailure) {
            val problem = verificationFailureText(failure.code)
            state = when {
                // Offline keeps what was shown.
                failure.code == "OFFLINE" -> state.copy(loadFailure = problem)
                // Nothing of someone who may no longer see it stays, their own words included.
                failure.status == 401 || failure.status == 403 -> VerificationState(busy = true, loadFailure = problem).also { keys.clear() }
                else -> state.copy(record = null, organizations = emptyList(), resources = emptyMap(), loadFailure = problem)
            }
        }
    }

    // Signing out interrupts the request, not only what would follow it.
    private suspend fun <T> call(block: () -> T): T = runInterruptible(io) { block() }

    /** Runs one thing at a time, so a second tap sends nothing. */
    private fun work(keepNotice: Boolean = false, block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = state.notice.takeIf { keepNotice })
        viewModelScope.launch { try { block() } finally { state = state.copy(busy = false) } }
    }

    override fun onCleared() {
        keys.clear()
        state = VerificationState()
    }

    private companion object {
        const val APPLICATION = "application"
        const val APPEAL = "appeal "
        const val ADDRESS = "address"
    }
}

@StringRes
internal fun verificationFailureText(code: String): Int = when (code) {
    "INVALID_VERIFICATION_APPLICATION", "INVALID_VERIFICATION_SUBJECT", "INVALID_VERIFICATION_APPEAL" -> R.string.verification_invalid
    "VERIFICATION_SUBJECT_FORBIDDEN" -> R.string.verification_subject_forbidden
    "RESOURCE_STEWARDSHIP_REQUIRED" -> R.string.verification_stewardship_required
    "VERIFICATION_ATTACHMENT_NOT_CLEAN" -> R.string.verification_file_not_ready
    "VERIFICATION_APPLICATION_OPEN" -> R.string.verification_application_open
    "VERIFICATION_APPEAL_FORBIDDEN", "VERIFICATION_APPEAL_NOT_AVAILABLE", "VERIFICATION_APPLICATION_NOT_FOUND" ->
        R.string.verification_appeal_unavailable
    "VERIFICATION_APPEAL_OPEN" -> R.string.verification_appeal_open
    "INVALID_EXACT_PUBLIC_ADDRESS" -> R.string.verification_address_invalid
    "EXACT_ADDRESS_REQUEST_OPEN" -> R.string.verification_address_open
    else -> memberFailureText(code)
}
