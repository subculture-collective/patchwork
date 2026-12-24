package org.example.patchwork.shell.groups

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.chat.ChatScreen
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.chat.chatModel
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.ui.displayTime

@Composable
fun GroupsScreen(member: Member) {
    val model = viewModel { GroupsViewModel(GroupsApi(member.api, member.did)) }
    val chat = chatModel(member)
    val activity = LocalContext.current as? Activity
    DisposableEffect(model) { onDispose { if (activity?.isChangingConfigurations != true) model.forgetTokens() } }
    val links = LocalMemberLinks.current
    val linked = links.target as? LinkTarget.Group
    if (chat.state.target != null && linked == null) {
        ChatScreen(chat)
        return
    }
    // Also after a conversation, because it may have ended.
    LaunchedEffect(Unit) { if (linked == null) model.reload() }
    LaunchedEffect(linked, model.state.busy) {
        if (linked == null || model.state.busy) return@LaunchedEffect
        chat.close()
        model.show(linked.id)
        links.arrived()
    }
    BackHandler(enabled = model.state.openId != null) { model.open(null) }
    GroupsPanel(model.state, member.did, model, chat::open)
}

@Composable
fun GroupsPanel(state: GroupsState, did: String, actions: GroupsActions, chat: (ChatTarget) -> Unit = {}) {
    if (state.busy) Text(stringResource(R.string.groups_loading),
        Modifier.testTag("groups.loading").semantics { liveRegion = LiveRegionMode.Polite })
    val open = state.data?.groups?.find { it.id == state.openId }
    if (open != null) {
        TextButton(onClick = { actions.open(null) }, modifier = Modifier.testTag("groups.back")) {
            Text(stringResource(R.string.groups_back))
        }
        Notice(state, GroupsArea.LOAD)
        Notice(state, GroupsArea.GROUPS)
        GroupDetail(open, did, state, actions, chat)
        return
    }
    Notice(state, GroupsArea.LOAD)
    // A group that could not be read again still says what happened, and its token is only shown once.
    groupDetailAreas.forEach { Notice(state, it) }
    state.issued?.let { IssuedToken(state, it) }
    if (state.linked) SharedLink(state, actions)
    OutlinedButton(onClick = actions::reload, enabled = !state.busy, modifier = Modifier.testTag("groups.refresh")) {
        Text(stringResource(R.string.groups_refresh))
    }
    Heading(R.string.groups_mine)
    Notice(state, GroupsArea.GROUPS)
    state.data?.let { data ->
        if (data.groups.isEmpty()) Text(stringResource(R.string.groups_none), Modifier.testTag("groups.none"))
        data.groups.forEach { group ->
            OutlinedCard(onClick = { actions.open(group.id) }, enabled = !state.busy && group.status == "active",
                modifier = Modifier.fillMaxWidth().testTag("groups.open.${group.id}")) {
                Column(Modifier.padding(16.dp)) {
                    Text(group.name, style = MaterialTheme.typography.titleMedium)
                    Text(roleAndStatus(group))
                    val waiting = data.requests.count { it.groupId == group.id }
                    if (waiting > 0) Text(pluralStringResource(R.plurals.groups_requests_waiting, waiting, waiting))
                }
            }
        }
    }
    NewGroup(state, actions)
    Invitations(state, actions)
    Applications(state, actions, chat)
    if (!state.linked) SharedLink(state, actions)
}

@Composable
private fun GroupDetail(group: Group, did: String, state: GroupsState, actions: GroupsActions, chat: (ChatTarget) -> Unit) {
    val busy = state.busy
    var confirming by remember(group.id) { mutableStateOf(false) }
    Text(group.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    if (group.description.isNotBlank()) Text(group.description)
    Text(group.purpose)
    Text(roleAndStatus(group), Modifier.testTag("groups.role"))
    Rooms(group, state, actions, chat)
    GroupAdmin(group, did, state, actions, chat)
    if (group.role == "owner") Text(stringResource(R.string.groups_owner_cannot_leave), Modifier.testTag("groups.owner"))
    if (group.canLeave) OutlinedButton(onClick = { confirming = true }, enabled = !busy,
        modifier = Modifier.testTag("groups.leave")) { Text(stringResource(R.string.groups_leave)) }
    CloseGroup(group, state, actions)
    if (confirming && group.canLeave) AlertDialog(onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.groups_leave_title)) },
        text = { Text(stringResource(R.string.groups_leave_warning)) },
        confirmButton = {
            TextButton(onClick = { confirming = false; actions.leave(group.id) }, enabled = !busy,
                modifier = Modifier.testTag("groups.leave.confirm")) { Text(stringResource(R.string.groups_leave)) }
        },
        dismissButton = {
            TextButton(onClick = { confirming = false }, modifier = Modifier.testTag("groups.leave.cancel")) {
                Text(stringResource(R.string.groups_stay))
            }
        })
}

@Composable
private fun Invitations(state: GroupsState, actions: GroupsActions) {
    Heading(R.string.groups_invitations)
    state.data?.let { data ->
        if (data.invitations.isEmpty()) Text(stringResource(R.string.groups_no_invitations))
        data.invitations.forEach { invitation ->
            OutlinedCard(Modifier.fillMaxWidth().testTag("groups.invitation.${invitation.id}")) {
                Column(Modifier.padding(16.dp)) {
                    Text(invitation.groupName, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.groups_invited_by, state.accountName(invitation.invitedBy),
                        stringResource(roleText(invitation.role)), displayTime(invitation.expiresAt)))
                }
            }
        }
    }
    Text(stringResource(R.string.groups_token_help))
    // A password keyboard does not learn or suggest what is typed. The token stays readable.
    OutlinedTextField(state.token, actions::editToken, enabled = !state.busy, singleLine = true,
        label = { Text(stringResource(R.string.groups_token)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("groups.token"))
    Button(onClick = { actions.respond(true) }, enabled = !state.busy && state.token.isNotBlank(),
        modifier = Modifier.testTag("groups.accept")) { Text(stringResource(R.string.groups_accept)) }
    OutlinedButton(onClick = { actions.respond(false) }, enabled = !state.busy && state.token.isNotBlank(),
        modifier = Modifier.testTag("groups.decline")) { Text(stringResource(R.string.groups_decline)) }
    Notice(state, GroupsArea.INVITATION)
}

@Composable
private fun Applications(state: GroupsState, actions: GroupsActions, chat: (ChatTarget) -> Unit) {
    Heading(R.string.groups_applications)
    Notice(state, GroupsArea.APPLICATIONS)
    val data = state.data ?: return
    if (data.applications.isEmpty()) Text(stringResource(R.string.groups_no_applications))
    data.applications.forEach { application ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("groups.application.${application.id}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(application.groupName, style = MaterialTheme.typography.titleMedium)
                application.introduction?.let { Text(it) }
                Text(stringResource(applicationText(application.status)))
                if (application.status == "pending") {
                    Text(stringResource(R.string.groups_expires, displayTime(application.expiresAt)))
                    OpenRequestChat(application.id, application.conversationId, application.groupName, state.busy, chat)
                    OutlinedButton(onClick = { actions.withdraw(application) }, enabled = !state.busy,
                        modifier = Modifier.testTag("groups.withdraw.${application.id}")) {
                        Text(stringResource(R.string.groups_withdraw))
                    }
                }
            }
        }
    }
}

/** The conversation about a request to join, with the group or with the applicant, while the server names one. */
@Composable
internal fun OpenRequestChat(request: String, conversation: String?, name: String, busy: Boolean, chat: (ChatTarget) -> Unit) {
    if (conversation != null) OutlinedButton(onClick = { chat(ChatTarget.Conversation(conversation)) }, enabled = !busy,
        modifier = Modifier.testTag("groups.requestChat.$request")) { Text(stringResource(R.string.chat_open_application, name)) }
}

@Composable
private fun SharedLink(state: GroupsState, actions: GroupsActions) {
    Heading(R.string.groups_link_heading)
    OutlinedTextField(state.link, actions::editLink, enabled = !state.busy, singleLine = true,
        label = { Text(stringResource(R.string.groups_link)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("groups.link"))
    Button(onClick = actions::find, enabled = !state.busy && state.link.isNotBlank(),
        modifier = Modifier.testTag("groups.find")) { Text(stringResource(R.string.groups_find)) }
    Notice(state, GroupsArea.LINK)
    val group = state.found ?: return
    Text(group.name, Modifier.testTag("groups.found").semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    Text(group.purpose)
    if (group.description.isNotBlank()) Text(group.description)
    Text(pluralStringResource(R.plurals.groups_member_count, group.memberCount, group.memberCount))
    // Without knowing what this member already has, applying is not offered.
    val data = state.data ?: return
    if (data.groups.any { it.id == group.id }) {
        Text(stringResource(R.string.groups_already_member), Modifier.testTag("groups.member"))
    } else if (data.applications.any { it.groupId == group.id && it.status == "pending" }) {
        Text(stringResource(R.string.groups_join_pending), Modifier.testTag("groups.pending"))
    } else {
        Text(stringResource(R.string.groups_join_privacy))
        OutlinedTextField(state.introduction, actions::editIntroduction, enabled = !state.busy, minLines = 3,
            label = { Text(stringResource(R.string.groups_introduction)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().testTag("groups.introduction"))
        Text(stringResource(R.string.groups_join_lifetime))
        Button(onClick = actions::apply, enabled = !state.busy && state.introduction.isNotBlank(),
            modifier = Modifier.testTag("groups.apply")) { Text(stringResource(R.string.groups_apply)) }
    }
}

@Composable
internal fun Heading(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)

@Composable
internal fun Notice(state: GroupsState, area: GroupsArea) {
    val notice = state.notice?.takeIf { it.area == area } ?: return
    val done = if (area == GroupsArea.NEW_GROUP) R.string.groups_created else R.string.groups_updated
    Text(stringResource(notice.code?.let { failureText(area, it) } ?: done),
        Modifier.testTag("groups.notice.${area.name.lowercase()}").semantics { liveRegion = LiveRegionMode.Polite })
}

/** Private, missing, closed and blocked groups get one sentence, so they cannot be told apart. */
@StringRes
private fun failureText(area: GroupsArea, code: String): Int =
    adminFailureText(area, code) ?: roomFailureText(area, code) ?: when (code) {
    // A list fails as a whole, so it must not say that "this group" is the problem.
    "GROUP_NOT_FOUND", "GROUP_CLOSED", "GROUP_MODERATED", "GROUP_PARTICIPANTS_BLOCKED", "REQUEST_NOT_VISIBLE" ->
        if (area == GroupsArea.LOAD) R.string.member_failed else R.string.groups_unavailable
    "OWNERSHIP_TRANSFER_REQUIRED" -> R.string.groups_owner_cannot_leave
    "GROUP_INVITATION_NOT_FOUND", "INVALID_GROUP_INVITATION" -> R.string.groups_invitation_unavailable
    "GROUP_INVITATION_EXPIRED" -> R.string.groups_invitation_expired
    "GROUP_JOIN_CLOSED" -> R.string.groups_join_closed
    "GROUP_JOIN_PENDING" -> R.string.groups_join_pending
    "ALREADY_GROUP_MEMBER" -> R.string.groups_already_member
    "INVALID_GROUP_JOIN" -> R.string.groups_join_invalid
    "INVALID_GROUP_LINK" -> R.string.groups_link_invalid
    "INTRODUCTION_UNSENT" -> R.string.links_introduction_unsent
    else -> memberFailureText(code)
}

@Composable
private fun roleAndStatus(group: Group) =
    stringResource(R.string.groups_role_status, stringResource(roleText(group.role)), stringResource(statusText(group.status)))

@StringRes
internal fun roleText(role: String) = when (role) {
    "owner" -> R.string.groups_role_owner
    "moderator" -> R.string.groups_role_moderator
    "member" -> R.string.groups_role_member
    else -> R.string.groups_role_unknown
}

@StringRes
internal fun statusText(status: String) = when (status) {
    "active" -> R.string.groups_status_active
    "closed" -> R.string.status_closed
    else -> R.string.status_unknown
}

@StringRes
private fun applicationText(status: String) = when (status) {
    "pending" -> R.string.groups_application_pending
    "approved" -> R.string.groups_application_approved
    "declined" -> R.string.groups_application_declined
    "withdrawn" -> R.string.groups_application_withdrawn
    "expired" -> R.string.groups_application_expired
    else -> R.string.status_unknown
}
