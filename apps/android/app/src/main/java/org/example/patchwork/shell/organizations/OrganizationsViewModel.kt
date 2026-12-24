package org.example.patchwork.shell.organizations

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

const val MAX_NAME = 160
const val MAX_DESCRIPTION = 2000

/** Where on the screen the outcome of a request belongs. */
enum class OrganizationsArea { TOP, JOIN, CREATE, MEMBERS, INVITE }

data class OrganizationsNotice(val area: OrganizationsArea, @StringRes val text: Int)

/** The members of one organization, with whatever handles could be looked up. */
data class Roster(val organizationId: String, val members: List<OrganizationMember>, val handles: Map<String, String>)

data class OrganizationsState(
    val organizations: List<MyOrganization>? = null,
    val openId: String? = null,
    val roster: Roster? = null,
    @StringRes val loadFailure: Int? = null,
    val token: String = "",
    val name: String = "",
    val description: String = "",
    val invitee: String = "",
    val found: Account? = null,
    @StringRes val lookup: Int? = null,
    val inviteRole: String = "steward",
    val code: String? = null,
    val busy: Boolean = false,
    val notice: OrganizationsNotice? = null
) {
    /** The organization on screen. One the member no longer belongs to cannot be. */
    val open: MyOrganization? get() = organizations?.find { it.id == openId }

    // Invitation codes must not reach a log through this object.
    override fun toString() = "OrganizationsState(redacted)"
}

interface OrganizationsActions {
    fun reload()
    fun open(id: String?)
    fun editToken(value: String)
    fun accept()
    fun editName(value: String)
    fun editDescription(value: String)
    fun create()
    fun editInvitee(value: String)
    fun chooseInviteRole(role: String)
    fun invite()
    fun changeRole(member: OrganizationMember, role: String)
    fun remove(member: OrganizationMember)
}

/** Holds private text, so it lives with the signed-in member and is never saved. */
class OrganizationsViewModel(
    private val api: OrganizationsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val lookupDelay: Long = 450
) : ViewModel(scope), OrganizationsActions {
    var state by mutableStateOf(OrganizationsState())
        private set

    // One key for each change until it succeeds. The change itself is in the name, so editing it makes a new key.
    private val keys = mutableMapOf<String, String>()
    private var lookup: Job? = null

    override fun reload() = work { refresh() }

    override fun open(id: String?) {
        lookup?.cancel()
        state = state.copy(openId = id, roster = null, notice = null, code = null,
            invitee = "", found = null, lookup = null, inviteRole = "steward")
        if (id != null) reload()
    }

    /** Leaving the screen forgets both invitation codes, as leaving the web page does. */
    fun forgetCodes() {
        // The name of an unfinished accept holds the code it was tried with.
        keys.keys.removeAll { it.startsWith("accept:") }
        state = state.copy(token = "", code = null)
    }

    override fun editToken(value: String) { state = state.copy(token = value) }
    override fun editName(value: String) { state = state.copy(name = value) }
    override fun editDescription(value: String) { state = state.copy(description = value) }
    override fun chooseInviteRole(role: String) { state = state.copy(inviteRole = role) }

    override fun accept() {
        val token = state.token.trim()
        if (token.isEmpty()) return
        change(OrganizationsArea.JOIN, "accept:$token", { api.accept(token, it) }) { joined ->
            copy(openId = joined, token = "", notice = done(OrganizationsArea.TOP, R.string.organizations_accepted))
        }
    }

    override fun create() {
        val name = state.name.trim()
        val description = state.description.trim()
        if (name.isEmpty() || name.length > MAX_NAME || description.length > MAX_DESCRIPTION) return
        change(OrganizationsArea.CREATE, "create:$name\u0000$description", { api.create(name, description, it) }) { id ->
            copy(openId = id, name = "", description = "",
                notice = done(OrganizationsArea.TOP, R.string.organizations_created))
        }
    }

    /** Finds the account once typing pauses, so only a real account can be invited. */
    override fun editInvitee(value: String) {
        lookup?.cancel()
        state = state.copy(invitee = value, found = null, lookup = null)
        val identifier = value.trim()
        if (identifier.isEmpty()) return
        lookup = viewModelScope.launch {
            delay(lookupDelay)
            state = state.copy(lookup = R.string.organizations_checking)
            state = try {
                state.copy(found = withContext(io) { api.resolve(identifier) }, lookup = null)
            } catch (failure: MemberFailure) {
                state.copy(lookup = when (failure.code) {
                    "IDENTITY_NOT_FOUND", "INVALID_IDENTIFIER" -> R.string.organizations_not_found
                    "OFFLINE" -> R.string.member_offline
                    else -> R.string.organizations_lookup_unavailable
                })
            }
        }
    }

    override fun invite() {
        val organization = state.open ?: return
        val account = state.found ?: return
        val role = state.inviteRole
        change(OrganizationsArea.INVITE, "invite:${organization.id}:${account.did}:$role",
            { api.invite(organization.id, account.did, role, it) }) { code ->
            copy(code = code, invitee = "", found = null,
                notice = done(OrganizationsArea.INVITE, R.string.organizations_invitation_created))
        }
    }

    override fun changeRole(member: OrganizationMember, role: String) {
        val organization = state.open ?: return
        if (role == member.role) return
        change(OrganizationsArea.MEMBERS, "role:${organization.id}:${member.did}:$role",
            { api.changeRole(organization.id, member.did, role, it) }) {
            copy(notice = done(OrganizationsArea.MEMBERS, R.string.organizations_role_updated))
        }
    }

    override fun remove(member: OrganizationMember) {
        val organization = state.open ?: return
        change(OrganizationsArea.MEMBERS, "remove:${organization.id}:${member.did}",
            { api.remove(organization.id, member.did, it) }) {
            copy(notice = done(OrganizationsArea.MEMBERS, R.string.organizations_member_removed))
        }
    }

    private fun done(area: OrganizationsArea, @StringRes text: Int) = OrganizationsNotice(area, text)

    private fun <T> change(area: OrganizationsArea, name: String, request: (String) -> T,
        applied: OrganizationsState.(T) -> OrganizationsState) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        try {
            val result = withContext(io) { request(key) }
            // Earlier attempts are settled now. Repeating one of them is a new change.
            keys.clear()
            state = state.applied(result)
        } catch (failure: MemberFailure) {
            state = state.copy(notice = OrganizationsNotice(area, organizationFailureText(failure.code)))
            if (failure.code == "OFFLINE") return@work
        }
        // Whatever the server answered, what this member may do can have changed.
        refresh()
    }

    /** Runs one thing at a time. Signing out cancels it before its next request. */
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
            val organizations = withContext(io) { api.mine() }
            val gone = state.openId != null && organizations.none { it.id == state.openId }
            state = state.copy(organizations = organizations, loadFailure = null)
            if (gone) return close()
            val id = state.open?.id ?: return
            val members = withContext(io) { api.members(id) }
            val handles = withContext(io) {
                // Names are a convenience: without them the list still works.
                try { api.handles(members.map { it.did }) } catch (_: MemberFailure) { emptyMap() }
            }
            state = state.copy(roster = Roster(id, members, handles))
        } catch (failure: MemberFailure) {
            // Removed between the two requests.
            if (failure.code == "ORGANIZATION_MEMBERSHIP_REQUIRED") return close()
            // Offline keeps what was shown. Otherwise it may no longer be allowed, so none of it is offered.
            state = state.copy(roster = state.roster.takeIf { failure.code == "OFFLINE" },
                loadFailure = organizationFailureText(failure.code))
        }
    }

    /** A removed, missing and never-visible organization all read the same. */
    private fun close() {
        lookup?.cancel()
        state = state.copy(organizations = state.organizations?.filterNot { it.id == state.openId },
            openId = null, roster = null, code = null, invitee = "", found = null, lookup = null,
            notice = OrganizationsNotice(OrganizationsArea.TOP, R.string.organizations_unavailable))
    }
}

@StringRes
internal fun organizationFailureText(code: String): Int = when (code) {
    "INVITATION_NOT_ACCEPTABLE" -> R.string.organizations_invitation_refused
    "INVITATION_EXPIRED" -> R.string.organizations_invitation_expired
    "INVALID_INVITATION_TOKEN" -> R.string.organizations_invitation_invalid
    "INVALID_ORGANIZATION" -> R.string.organizations_invalid
    "ORGANIZATION_MEMBER_EXISTS" -> R.string.organizations_member_exists
    "OWNER_ROLE_IMMUTABLE" -> R.string.organizations_owner_fixed
    "ORGANIZATION_ROLE_FORBIDDEN", "ORGANIZATION_CAPABILITY_REQUIRED" -> R.string.organizations_role_forbidden
    "ORGANIZATION_MEMBER_REMOVE_FORBIDDEN" -> R.string.organizations_remove_forbidden
    "ORGANIZATION_MEMBERSHIP_REQUIRED" -> R.string.organizations_membership_gone
    else -> memberFailureText(code)
}
