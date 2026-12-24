package org.example.patchwork.shell.groups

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
import org.example.patchwork.shell.organizations.Account

/** Where on the screen the outcome of a request belongs. */
enum class GroupsArea { LOAD, GROUPS, INVITATION, APPLICATIONS, LINK, REQUESTS, MEMBERS, INVITE, OUTGOING,
    NEW_GROUP, NEW_ROOM, ROOM_CLOSE, GROUP_CLOSE }

/** Outcomes shown inside an open group. */
val groupDetailAreas = listOf(GroupsArea.REQUESTS, GroupsArea.MEMBERS, GroupsArea.INVITE, GroupsArea.OUTGOING,
    GroupsArea.NEW_ROOM, GroupsArea.ROOM_CLOSE, GroupsArea.GROUP_CLOSE)

/** A null [code] means the change was made. */
data class GroupsNotice(val area: GroupsArea, val code: String? = null)

/** A new invitation's token. The server answers it once, and it works like a password. */
data class IssuedInvitation(val inviteeDid: String, val token: String) {
    override fun toString() = "IssuedInvitation(redacted)"
}

data class GroupsState(
    val data: MyGroups? = null,
    val openId: String? = null,
    val found: PublicGroup? = null,
    val token: String = "",
    val link: String = "",
    /** The link came from outside the app, so its group comes first on the screen. */
    val linked: Boolean = false,
    val introduction: String = "",
    val busy: Boolean = false,
    val notice: GroupsNotice? = null,
    val handles: Map<String, String> = emptyMap(),
    val invitee: String = "",
    val account: Account? = null,
    @StringRes val lookup: Int? = null,
    val inviteRole: String = "member",
    val issued: IssuedInvitation? = null,
    // Each form is here while it is open.
    val newGroup: GroupForm? = null,
    val newRoom: RoomForm? = null,
    /** Null until the server has listed them. */
    val linkable: List<LinkableRequest>? = null
) {
    // Tokens and introductions must not reach a log through this object.
    override fun toString() = "GroupsState(redacted)"
}

interface GroupsActions {
    fun reload()
    fun open(id: String?)
    fun leave(id: String)
    fun editToken(value: String)
    fun respond(accept: Boolean)
    fun withdraw(application: Application)
    fun editLink(value: String)
    fun find()
    fun editIntroduction(value: String)
    fun apply()
    fun decide(request: JoinRequest, approve: Boolean)
    fun editInvitee(value: String)
    fun chooseInviteRole(role: String)
    fun invite()
    fun revoke(invitation: OutgoingInvitation)
    fun changeRole(person: GroupPerson, role: String)
    fun remove(person: GroupPerson)
    fun transfer(person: GroupPerson)
    /** Opens, changes or, with null, closes the form. */
    fun editGroup(form: GroupForm?)
    fun editRoom(form: RoomForm?)
    fun loadLinkable()
    fun createGroup()
    fun createRoom()
    fun closeRoom(room: GroupRoom)
    fun closeGroup()
}

/** Holds private text, so it lives with the signed-in member and is never saved. */
class GroupsViewModel(
    private val api: GroupsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val lookupDelay: Long = 450
) : ViewModel(scope), GroupsActions {
    var state by mutableStateOf(GroupsState())
        private set

    // One key for each change until it succeeds. The change itself is in the name, so editing it makes a new key.
    private val keys = mutableMapOf<String, String>()
    private var lookup: Job? = null

    private val openGroup get() = state.data?.groups?.find { it.id == state.openId }

    override fun reload() = work { refresh() }

    override fun open(id: String?) {
        forgetInvitation()
        state = state.copy(openId = id, notice = null)
        if (id != null) reload()
    }

    override fun leave(id: String) =
        change(GroupsArea.GROUPS, "leave:$id", { api.leave(id, it) }) { copy(openId = null) }

    override fun editToken(value: String) { state = state.copy(token = value) }

    override fun respond(accept: Boolean) {
        val token = state.token.trim()
        if (token.isEmpty()) return
        change(GroupsArea.INVITATION, "invitation:$accept:$token", { api.respond(token, accept, it) }) { copy(token = "") }
    }

    override fun withdraw(application: Application) = change(GroupsArea.APPLICATIONS, "withdraw:${application.id}",
        { api.withdraw(application.groupId, application.id, it) })

    // A different link must not keep the last group or what was written to it.
    override fun editLink(value: String) {
        state = state.copy(link = value, found = null, introduction = "")
    }

    override fun find() {
        val id = sharedGroupId(state.link)
        if (id == null) {
            state = state.copy(found = null, notice = GroupsNotice(GroupsArea.LINK, "INVALID_GROUP_LINK"))
            return
        }
        work {
            val found = attempt(GroupsArea.LINK) { api.publicGroup(id) }
            state = state.copy(found = found)
            // Membership and pending applications decide whether applying is offered.
            if (found != null) refresh()
        }
    }

    /** A link to group [id] came from outside the app: the member's own group opens, any other as if its link was pasted. */
    fun show(id: String) {
        // What someone wrote to another group is not thrown away.
        if (state.introduction.isNotBlank() && state.found?.id != id) {
            open(null)
            work {
                refresh()
                state = state.copy(linked = true, notice = GroupsNotice(GroupsArea.LINK, "INTRODUCTION_UNSENT"))
            }
            return
        }
        forgetInvitation()
        state = state.copy(openId = null)
        work {
            refresh()
            if (state.data?.groups?.any { it.id == id && it.status == "active" } == true) {
                state = state.copy(openId = id)
                refresh()
            } else {
                if (state.found?.id != id) state = state.copy(link = id, found = null)
                state = state.copy(linked = true)
                val found = attempt(GroupsArea.LINK) { api.publicGroup(id) }
                state = state.copy(found = found)
            }
        }
    }

    // The server refuses control characters, so a line break becomes a space.
    override fun editIntroduction(value: String) {
        state = state.copy(introduction = value.replace(Regex("[\\x00-\\x1f\\x7f-\\x9f]"), " ")
            .take(1000).dropLastWhile(Char::isHighSurrogate))
    }

    override fun apply() {
        val group = state.found ?: return
        val introduction = state.introduction.trim()
        if (introduction.isEmpty()) return
        change(GroupsArea.LINK, "apply:${group.id}:$introduction",
            { api.apply(group.id, introduction, it) }) { copy(introduction = "") }
    }

    override fun decide(request: JoinRequest, approve: Boolean) = change(GroupsArea.REQUESTS, "decide:${request.id}:$approve",
        { api.decide(request.groupId, request.id, approve, it) })

    override fun chooseInviteRole(role: String) { state = state.copy(inviteRole = role) }

    /** Finds the account once typing pauses, so only a real account can be invited. */
    override fun editInvitee(value: String) {
        lookup?.cancel()
        state = state.copy(invitee = value, account = null, lookup = null)
        val identifier = value.trim()
        if (identifier.isEmpty()) return
        lookup = viewModelScope.launch {
            delay(lookupDelay)
            state = state.copy(lookup = R.string.groups_lookup_checking)
            state = try {
                state.copy(account = withContext(io) { api.resolve(identifier) }, lookup = null)
            } catch (failure: MemberFailure) {
                state.copy(lookup = when (failure.code) {
                    "IDENTITY_NOT_FOUND", "INVALID_IDENTIFIER" -> R.string.groups_lookup_not_found
                    "OFFLINE" -> R.string.member_offline
                    else -> R.string.groups_lookup_unavailable
                })
            }
        }
    }

    override fun invite() {
        val group = openGroup ?: return
        val account = state.account ?: return
        val role = state.inviteRole.takeIf { it in group.invitableRoles } ?: "member"
        change(GroupsArea.INVITE, "invite:${group.id}:${account.did}:$role",
            { api.invite(group.id, account.did, role, it) }) { token ->
            copy(issued = IssuedInvitation(account.did, token), invitee = "", account = null,
                handles = account.handle?.let { handles + (account.did to it) } ?: handles)
        }
    }

    override fun revoke(invitation: OutgoingInvitation) = change(GroupsArea.OUTGOING, "revoke:${invitation.id}",
        { api.revoke(invitation.groupId, invitation.id, it) }) {
        // A revoked token no longer works, so it is not left on screen.
        copy(issued = issued?.takeIf { it.inviteeDid != invitation.inviteeDid })
    }

    override fun changeRole(person: GroupPerson, role: String) {
        val id = state.openId ?: return
        change(GroupsArea.MEMBERS, "role:$id:${person.did}:$role", { api.changeRole(id, person.did, role, it) })
    }

    override fun remove(person: GroupPerson) {
        val id = state.openId ?: return
        change(GroupsArea.MEMBERS, "remove:$id:${person.did}", { api.remove(id, person.did, it) })
    }

    override fun transfer(person: GroupPerson) {
        val id = state.openId ?: return
        change(GroupsArea.MEMBERS, "transfer:$id:${person.did}", { api.transfer(id, person.did, it) })
    }

    // What the server's schema allows. A request is only ever one it listed, never an address.
    override fun editGroup(form: GroupForm?) {
        val opening = state.newGroup == null && form != null
        state = state.copy(newGroup = form?.let {
            it.copy(name = it.name.upTo(80), description = it.description.upTo(1000), purpose = it.purpose.upTo(300),
                link = listed(it.link))
        })
        // What may be linked can have changed since the last form.
        if (opening) loadLinkable()
    }

    override fun editRoom(form: RoomForm?) {
        val opening = state.newRoom == null && form != null
        state = state.copy(newRoom = form?.let { it.copy(name = it.name.upTo(80), link = listed(it.link)) })
        if (opening) loadLinkable()
    }

    private fun String.upTo(length: Int) = take(length).dropLastWhile(Char::isHighSurrogate)
    private fun listed(uri: String) = uri.takeIf { state.linkable.orEmpty().any { request -> request.uri == uri } }.orEmpty()

    override fun loadLinkable() = work { readLinkable() }

    private suspend fun readLinkable() {
        // Without an answer the last list stays, so a chosen request is never sent without being shown.
        val requests = try { withContext(io) { api.linkableRequests() } } catch (_: MemberFailure) { return }
        state = state.copy(linkable = requests)
        state = state.copy(newGroup = state.newGroup?.let { it.copy(link = listed(it.link)) },
            newRoom = state.newRoom?.let { it.copy(link = listed(it.link)) })
    }

    override fun createGroup() {
        val form = state.newGroup?.takeIf { it.complete } ?: return
        val name = listOf(form.name, form.description, form.purpose, form.visibility, form.link)
        change(GroupsArea.NEW_GROUP, "group:$name", { api.createGroup(form, it) }) { copy(newGroup = null) }
    }

    override fun createRoom() {
        val group = openGroup?.takeIf { it.canModerate } ?: return
        val form = state.newRoom?.takeIf { it.name.isNotBlank() } ?: return
        change(GroupsArea.NEW_ROOM, "room:${group.id}:${listOf(form.name, form.link)}",
            { api.createRoom(group.id, form, it) }) { copy(newRoom = null) }
    }

    override fun closeRoom(room: GroupRoom) {
        val group = openGroup?.takeIf { it.canModerate } ?: return
        change(GroupsArea.ROOM_CLOSE, "closeRoom:${group.id}:${room.id}", { api.closeRoom(group.id, room.id, it) })
    }

    // The closed group is not left open, and the token of a revoked invitation is not left on screen.
    override fun closeGroup() {
        val id = openGroup?.takeIf { it.canClose }?.id ?: return
        change(GroupsArea.GROUP_CLOSE, "close:$id", { api.close(id, it) }) {
            copy(openId = null, newRoom = null, issued = null, found = found?.takeIf { it.id != id })
        }
    }

    /** Leaving the screen forgets both invitation tokens, as leaving the web page does. */
    fun forgetTokens() {
        // The name of an unfinished response holds the token it was tried with.
        keys.keys.removeAll { it.startsWith("invitation:") }
        state = state.copy(token = "", issued = null, linked = false)
    }

    /** What was typed or issued for one group does not follow to another. */
    private fun forgetInvitation() {
        lookup?.cancel()
        state = state.copy(invitee = "", account = null, lookup = null, inviteRole = "member", issued = null, newRoom = null)
    }

    private fun <T : Any> change(area: GroupsArea, name: String, request: (String) -> T,
        applied: GroupsState.(T) -> GroupsState = { this }) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        val result = attempt(area) { request(key) }
        if (result != null) {
            // Earlier attempts are settled now. Repeating one of them is a new change.
            keys.clear()
            state = state.applied(result).copy(notice = GroupsNotice(area))
        } else {
            val code = state.notice?.code
            if (code == "OFFLINE") return@work
            if (area == GroupsArea.LINK && code == "GROUP_NOT_FOUND") state = state.copy(found = null)
            // A refused link can mean the list of requests is out of date.
            if ((area == GroupsArea.NEW_GROUP || area == GroupsArea.NEW_ROOM) &&
                (code == "REQUEST_NOT_VISIBLE" || code == "GROUP_PARTICIPANTS_BLOCKED")) readLinkable()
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

    private suspend fun <T : Any> attempt(area: GroupsArea, request: () -> T): T? = try {
        withContext(io) { request() }
    } catch (failure: MemberFailure) {
        state = state.copy(notice = GroupsNotice(area, failure.code))
        null
    }

    private suspend fun refresh() {
        try {
            // Separate steps, so signing out stops the second request.
            val (groups, invitations, outgoing) = withContext(io) { api.memberships() }
            val (applications, requests) = withContext(io) { api.joinRequests() }
            // A group that is no longer active does not stay open.
            val open = groups.find { it.id == state.openId && it.status == "active" }
            if (state.openId != null && open == null) close()
            state = state.copy(data = MyGroups(groups, invitations, applications, outgoing, requests))
            val people = invitations.map { it.invitedBy } + open?.members.orEmpty().map { it.did } +
                outgoing.filter { it.groupId == open?.id }.map { it.inviteeDid } +
                requests.filter { it.groupId == open?.id }.map { it.requesterDid }
            val handles = withContext(io) {
                // Names are a convenience: without them the lists still work.
                try { api.handles(people) } catch (_: MemberFailure) { emptyMap() }
            }
            state = state.copy(handles = state.handles + handles)
        } catch (failure: MemberFailure) {
            // Offline keeps what was shown. A refusal may mean it can no longer be seen.
            // Why a change was refused matters more than the reload failing after it.
            state = state.copy(data = state.data.takeIf { failure.code == "OFFLINE" },
                notice = state.notice?.takeIf { it.code != null } ?: GroupsNotice(GroupsArea.LOAD, failure.code))
        }
    }

    /** The open group is no longer this member's. What happened there is said on the list instead. */
    private fun close() {
        forgetInvitation()
        val notice = state.notice?.takeIf { it.code != null } ?: GroupsNotice(GroupsArea.GROUPS, "GROUP_NOT_FOUND")
        state = state.copy(openId = null,
            notice = if (notice.area in groupDetailAreas) notice.copy(area = GroupsArea.GROUPS) else notice)
    }
}
