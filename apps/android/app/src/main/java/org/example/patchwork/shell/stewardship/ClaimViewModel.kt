package org.example.patchwork.shell.stewardship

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
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.organizations.canAdminister

const val MIN_EVIDENCE = 20
const val MAX_EVIDENCE = 2000

/** The member's part of one listing page. */
data class ClaimState(
    val uri: String? = null,
    /** The member's own claims on this listing. */
    val claims: List<Claim>? = null,
    /** The organizations the member may claim for. Read when the form opens. */
    val organizations: List<MyOrganization>? = null,
    val formOpen: Boolean = false,
    val organizationId: String? = null,
    val evidence: String = "",
    /** The server said another claim already holds the listing. */
    val taken: Boolean = false,
    val busy: Boolean = false,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null
) {
    /** An organization with a claim still open cannot send a second one. */
    val choices: List<MyOrganization> get() = organizations.orEmpty().filter { organization ->
        claims.orEmpty().none { it.organizationId == organization.id && it.status == "pending" }
    }
    val chosen: MyOrganization? get() = choices.find { it.id == organizationId } ?: choices.firstOrNull()

    // Evidence is private and must not reach a log through this object.
    override fun toString() = "ClaimState(redacted)"
}

interface ClaimActions {
    fun retry()
    fun start()
    fun chooseOrganization(id: String)
    fun editEvidence(value: String)
    fun submit()
    fun cancel()
}

/** Holds private evidence, so it lives with the signed-in member and is never saved. */
class ClaimViewModel(
    private val did: String,
    private val api: StewardshipApi,
    private val organizations: OrganizationsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), ClaimActions {
    var state by mutableStateOf(ClaimState())
        private set

    // One key for each claim until it is sent. The claim itself is in the name, so editing it makes a new key.
    private val keys = mutableMapOf<String, String>()
    private var job: Job? = null

    /** Shows the listing at [uri] and reads where the member's claims on it stand. */
    fun show(uri: String) {
        if (uri != state.uri) {
            job?.cancel()
            keys.clear()
            state = ClaimState(uri)
        }
        work { readClaims() }
    }

    /** Leaving the listing forgets what was typed, as leaving the web page does. */
    fun forget() {
        keys.clear()
        state = state.copy(formOpen = false, evidence = "", notice = null)
    }

    override fun retry() = work {
        readClaims()
        if (state.formOpen) readOrganizations()
    }

    override fun start() {
        if (state.busy) return
        state = state.copy(formOpen = true)
        work { readOrganizations() }
    }

    override fun chooseOrganization(id: String) { state = state.copy(organizationId = id) }
    override fun editEvidence(value: String) { state = state.copy(evidence = value) }
    override fun cancel() = forget()

    override fun submit() {
        val uri = state.uri ?: return
        val organization = state.chosen ?: return
        val evidence = state.evidence.trim()
        if (evidence.length !in MIN_EVIDENCE..MAX_EVIDENCE) return
        val key = keys.getOrPut("${organization.id}\u0000$evidence") { UUID.randomUUID().toString() }
        work {
            try {
                withContext(io) { api.submitClaim(uri, organization.id, evidence, key) }
                keys.clear()
                state = state.copy(formOpen = false, evidence = "", notice = R.string.stewardship_submitted)
            } catch (failure: MemberFailure) {
                val taken = failure.code == "RESOURCE_ALREADY_CLAIMED"
                state = state.copy(notice = claimFailureText(failure.code), taken = state.taken || taken,
                    formOpen = state.formOpen && !taken, evidence = if (taken) "" else state.evidence)
                if (failure.code == "OFFLINE") return@work
                if (failure.code == "ORGANIZATION_MANAGER_REQUIRED") readOrganizations()
            }
            readClaims()
        }
    }

    /** Runs one thing at a time. Signing out cancels it before its next request. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        job = viewModelScope.launch {
            block()
            state = state.copy(busy = false)
        }
    }

    private suspend fun readClaims() {
        val uri = state.uri ?: return
        state = try {
            val claims = withContext(io) { api.claims(did) }.filter { it.resourceUri == uri }
            state.copy(claims = claims, loadFailure = null)
        } catch (failure: MemberFailure) {
            state.copy(loadFailure = stewardshipLoadText(failure.code))
        }
    }

    private suspend fun readOrganizations() {
        state = try {
            val mine = withContext(io) { organizations.mine() }.filter { it.canAdminister }
            state.copy(organizations = mine, loadFailure = null)
        } catch (failure: MemberFailure) {
            // What this member may claim for is no longer known, so none of it is offered.
            state.copy(organizations = null, loadFailure = stewardshipLoadText(failure.code))
        }
    }
}

@StringRes
internal fun claimFailureText(code: String): Int = when (code) {
    "RESOURCE_ALREADY_CLAIMED" -> R.string.stewardship_taken
    "CLAIM_PENDING" -> R.string.stewardship_pending_refused
    "ORGANIZATION_MANAGER_REQUIRED" -> R.string.stewardship_manager_required
    "PUBLIC_LISTING_NOT_FOUND" -> R.string.stewardship_not_public
    else -> memberFailureText(code)
}

/** Text for a claim or stewardship list that could not be read. */
@StringRes
internal fun stewardshipLoadText(code: String): Int = when (code) {
    "ORGANIZATION_MEMBERSHIP_REQUIRED" -> R.string.organizations_membership_gone
    else -> memberFailureText(code).takeUnless { it == R.string.member_failed } ?: R.string.stewardship_load_failed
}
