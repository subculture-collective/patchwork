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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.organizations.MyOrganization
import org.example.patchwork.shell.organizations.OrganizationMember
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.organizations.canAdminister

/** What one organization looks after. [resources] and [members] are read only for roles that may use them. */
data class Holdings(val organizationId: String, val stewardships: List<Stewardship>,
    val resources: List<StewardedResource>, val members: List<OrganizationMember>, val handles: Map<String, String>)

data class StewardshipState(
    val organizations: List<MyOrganization>? = null,
    val claims: List<Claim>? = null,
    val selectedId: String? = null,
    val holdings: Holdings? = null,
    val resourceUri: String? = null,
    val stewardDid: String? = null,
    val busy: Boolean = false,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null
) {
    val selected: MyOrganization? get() = organizations?.find { it.id == selectedId }

    override fun toString() = "StewardshipState(redacted)"
}

interface StewardshipActions {
    fun reload()
    fun select(id: String)
    fun reconfirm(item: Stewardship)
    fun chooseResource(uri: String)
    fun chooseSteward(did: String)
    fun assign()
}

class StewardshipViewModel(
    private val did: String,
    private val api: StewardshipApi,
    private val organizations: OrganizationsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), StewardshipActions {
    var state by mutableStateOf(StewardshipState())
        private set

    // One key for each change until it succeeds, so a retry is applied once.
    private val keys = mutableMapOf<String, String>()

    override fun reload() = work { refresh() }

    override fun select(id: String) {
        if (state.busy || id == state.selectedId) return
        state = state.copy(selectedId = id, holdings = null, resourceUri = null, stewardDid = null)
        reload()
    }

    override fun chooseResource(uri: String) { state = state.copy(resourceUri = uri) }
    override fun chooseSteward(did: String) { state = state.copy(stewardDid = did) }

    override fun reconfirm(item: Stewardship) {
        val organization = state.selected ?: return
        if (!organization.canReconfirm(item, did)) return
        val name = "reconfirm:${organization.id}:${item.id}"
        change(name, name, { api.reconfirm(organization.id, item.id, it) }) {
            copy(notice = R.string.stewardship_reconfirmed)
        }
    }

    override fun assign() {
        val organization = state.selected?.takeIf { it.canAdminister } ?: return
        val uri = state.resourceUri ?: return
        val steward = state.stewardDid ?: return
        // Success settles every earlier attempt on this listing, so choosing that steward again is a new change.
        val listing = "assign:${organization.id}:$uri\u0000"
        change(listing + steward, listing, { api.assign(organization.id, uri, steward, it) }) {
            copy(resourceUri = null, stewardDid = null, notice = R.string.stewardship_assigned)
        }
    }

    private fun change(name: String, settles: String, request: (String) -> Unit,
        applied: StewardshipState.() -> StewardshipState) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        try {
            withContext(io) { request(key) }
            keys.keys.removeAll { it.startsWith(settles) }
            state = state.applied()
        } catch (failure: MemberFailure) {
            state = state.copy(notice = stewardshipFailureText(failure.code))
            if (failure.code == "OFFLINE") return@work
        }
        // Whatever the server answered, the dates and what this member may do can have changed.
        refresh()
    }

    /** Runs one thing at a time, so a second tap sends nothing. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch {
            block()
            state = state.copy(busy = false)
        }
    }

    private suspend fun refresh() {
        try {
            val mine = withContext(io) { organizations.mine() }
            val claims = withContext(io) { api.claims(did) }
            val selected = mine.find { it.id == state.selectedId } ?: mine.firstOrNull()
            // A choice made for one organization must not carry over to another.
            val same = selected?.id == state.selectedId
            state = state.copy(organizations = mine, claims = claims, selectedId = selected?.id,
                holdings = state.holdings.takeIf { same }, resourceUri = state.resourceUri.takeIf { same },
                stewardDid = state.stewardDid.takeIf { same }, loadFailure = null)
            if (selected == null) return
            val holdings = withContext(io) {
                val members = if (selected.canAdminister) organizations.members(selected.id) else emptyList()
                // Names are a convenience: without them the form still works.
                val handles = try { organizations.handles(members.map { it.did }) } catch (_: MemberFailure) {
                    emptyMap()
                }
                Holdings(selected.id, api.stewardships(selected.id),
                    if (selected.canListResources) api.resources(selected.id) else emptyList(), members, handles)
            }
            state = state.copy(holdings = holdings)
        } catch (failure: MemberFailure) {
            // Offline keeps what was shown. Otherwise it may no longer be allowed, so none of it is offered.
            state = state.copy(holdings = state.holdings.takeIf { failure.code == "OFFLINE" },
                loadFailure = stewardshipLoadText(failure.code))
        }
    }
}

@StringRes
internal fun stewardshipFailureText(code: String): Int = when (code) {
    "STEWARDSHIP_RECONFIRM_FORBIDDEN" -> R.string.stewardship_reconfirm_forbidden
    "STEWARDSHIP_NOT_FOUND" -> R.string.stewardship_gone
    "STEWARD_CAPABILITY_REQUIRED" -> R.string.stewardship_steward_required
    "ORGANIZATION_CAPABILITY_REQUIRED" -> R.string.organizations_role_forbidden
    // Assigning needs both the member and the listing's publisher to be active members.
    "ORGANIZATION_MEMBERSHIP_REQUIRED" -> R.string.stewardship_members_required
    else -> memberFailureText(code)
}
