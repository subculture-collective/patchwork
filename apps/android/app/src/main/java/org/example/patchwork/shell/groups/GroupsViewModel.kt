package org.example.patchwork.shell.groups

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
import org.example.patchwork.shell.member.MemberFailure

/** Where on the screen the outcome of a request belongs. */
enum class GroupsArea { LOAD, GROUPS, INVITATION, APPLICATIONS, LINK }

/** A null [code] means the change was made. */
data class GroupsNotice(val area: GroupsArea, val code: String? = null)

data class GroupsState(
    val data: MyGroups? = null,
    val openId: String? = null,
    val found: PublicGroup? = null,
    val token: String = "",
    val link: String = "",
    val introduction: String = "",
    val busy: Boolean = false,
    val notice: GroupsNotice? = null
)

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
}

/** Holds private text, so it lives with the signed-in member and is never saved. */
class GroupsViewModel(
    private val api: GroupsApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), GroupsActions {
    var state by mutableStateOf(GroupsState())
        private set

    // One key for each change until it succeeds. The change itself is in the name, so editing it makes a new key.
    private val keys = mutableMapOf<String, String>()

    override fun reload() = work { refresh() }

    override fun open(id: String?) {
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

    private fun change(area: GroupsArea, name: String, request: (String) -> Unit,
        applied: GroupsState.() -> GroupsState = { this }) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        if (attempt(area) { request(key) } != null) {
            keys.remove(name)
            state = state.applied().copy(notice = GroupsNotice(area))
        } else {
            val code = state.notice?.code
            if (code == "OFFLINE") return@work
            if (area == GroupsArea.LINK && code == "GROUP_NOT_FOUND") state = state.copy(found = null)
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
            val (groups, invitations) = withContext(io) { api.memberships() }
            val applications = withContext(io) { api.applications() }
            state = state.copy(data = MyGroups(groups, invitations, applications),
                openId = state.openId?.takeIf { id -> groups.any { it.id == id } })
        } catch (failure: MemberFailure) {
            // Offline keeps what was shown. A refusal may mean it can no longer be seen.
            // Why a change was refused matters more than the reload failing after it.
            state = state.copy(data = state.data.takeIf { failure.code == "OFFLINE" },
                notice = state.notice?.takeIf { it.code != null } ?: GroupsNotice(GroupsArea.LOAD, failure.code))
        }
    }
}
