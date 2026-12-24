package org.example.patchwork.shell.groups

import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.organizations.sensitiveClip
import org.example.patchwork.shell.safety.BlockButton
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayTime

/** An account by its verified handle, or in the web app's short form when it has none. */
internal fun GroupsState.accountName(did: String) = handles[did]?.let { "@$it" } ?: shortDid(did)

/** A change that is asked about first. [id] is the member's account, or the invitation. */
private data class Ask(val kind: String, val id: String)

/**
 * The people of one open group, and what the role the server gave this member lets them do about it.
 * The server checks every change again. Outcomes stay on screen after the controls for them are gone.
 */
@Composable
internal fun GroupAdmin(group: Group, did: String, state: GroupsState, actions: GroupsActions, chat: (ChatTarget) -> Unit) {
    var asking by remember(group.id) { mutableStateOf<Ask?>(null) }
    val outgoing = state.data?.outgoing.orEmpty().filter { it.groupId == group.id }
    Notice(state, GroupsArea.REQUESTS)
    if (group.canModerate) JoinRequests(group, state, actions, chat)

    Heading(R.string.groups_members)
    Notice(state, GroupsArea.MEMBERS)
    group.members.forEach { person ->
        val name = if (person.did == did) stringResource(R.string.groups_you) else state.accountName(person.did)
        Column(Modifier.fillMaxWidth().testTag("groups.person.${person.did}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(listOf(name, stringResource(roleText(person.role))).joinToString(" · "))
            if (person.did != did && group.canManage(person)) {
                val moderator = person.role == "moderator"
                OutlinedButton(onClick = { actions.changeRole(person, if (moderator) "member" else "moderator") },
                    enabled = !state.busy,
                    modifier = Modifier.testTag("groups.${if (moderator) "demote" else "promote"}.${person.did}")) {
                    Text(stringResource(if (moderator) R.string.groups_demote else R.string.groups_promote, name))
                }
                OutlinedButton(onClick = { asking = Ask("transfer", person.did) }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.transfer.${person.did}")) {
                    Text(stringResource(R.string.groups_transfer, name))
                }
            }
            if (person.did != did && group.canRemove(person)) {
                OutlinedButton(onClick = { asking = Ask("remove", person.did) }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.remove.${person.did}")) {
                    Text(stringResource(R.string.groups_remove, name))
                }
            }
            BlockButton(person.did, name)
        }
    }

    Notice(state, GroupsArea.INVITE)
    if (group.canModerate) Invite(group, state, actions)
    // The token is only shown once, so it stays even if this member's role has just changed.
    state.issued?.let { IssuedToken(state, it) }

    Notice(state, GroupsArea.OUTGOING)
    if (group.canModerate) {
        Heading(R.string.groups_outgoing)
        if (outgoing.isEmpty()) Text(stringResource(R.string.groups_no_outgoing))
        outgoing.forEach { invitation ->
            val name = state.accountName(invitation.inviteeDid)
            OutlinedCard(Modifier.fillMaxWidth().testTag("groups.outgoing.${invitation.id}")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(listOf(name, stringResource(roleText(invitation.role))).joinToString(" · "))
                    Text(stringResource(R.string.groups_expires, displayTime(invitation.expiresAt)))
                    OutlinedButton(onClick = { asking = Ask("revoke", invitation.id) }, enabled = !state.busy,
                        modifier = Modifier.testTag("groups.revoke.${invitation.id}")) {
                        Text(stringResource(R.string.groups_revoke, name))
                    }
                }
            }
        }
    }

    // Asked only while it is still allowed, so a change read meanwhile closes the question.
    val ask = asking ?: return
    val person = group.members.find { it.did == ask.id }
    val invitation = outgoing.find { it.id == ask.id }
    when {
        ask.kind == "transfer" && person != null && group.canManage(person) -> Confirmation(ask.kind,
            stringResource(R.string.groups_transfer_title, state.accountName(person.did)), R.string.groups_transfer_warning,
            R.string.groups_transfer_confirm, state.busy, { asking = null }) { actions.transfer(person) }
        ask.kind == "remove" && person != null && group.canRemove(person) -> Confirmation(ask.kind,
            stringResource(R.string.groups_remove_title, state.accountName(person.did)), R.string.groups_remove_warning,
            R.string.groups_remove_confirm, state.busy, { asking = null }) { actions.remove(person) }
        ask.kind == "revoke" && invitation != null && group.canModerate -> Confirmation(ask.kind,
            stringResource(R.string.groups_revoke_title, state.accountName(invitation.inviteeDid)), R.string.groups_revoke_warning,
            R.string.groups_revoke_confirm, state.busy, { asking = null }) { actions.revoke(invitation) }
    }
}

@Composable
internal fun Confirmation(kind: String, title: String, @StringRes warning: Int, @StringRes confirm: Int, busy: Boolean,
    close: () -> Unit, apply: () -> Unit) {
    AlertDialog(onDismissRequest = close,
        title = { Text(title) },
        text = { Text(stringResource(warning), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = { close(); apply() }, enabled = !busy,
                modifier = Modifier.testTag("groups.$kind.confirm")) { Text(stringResource(confirm)) }
        },
        dismissButton = {
            TextButton(onClick = close, modifier = Modifier.testTag("groups.$kind.cancel")) {
                Text(stringResource(R.string.groups_cancel))
            }
        })
}

@Composable
private fun JoinRequests(group: Group, state: GroupsState, actions: GroupsActions, chat: (ChatTarget) -> Unit) {
    val requests = state.data?.requests.orEmpty().filter { it.groupId == group.id }
    Heading(R.string.groups_requests)
    if (requests.isEmpty()) {
        Text(stringResource(R.string.groups_no_requests))
        return
    }
    Text(stringResource(R.string.groups_join_privacy))
    requests.forEach { request ->
        val name = state.accountName(request.requesterDid)
        OutlinedCard(Modifier.fillMaxWidth().testTag("groups.request.${request.id}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                request.introduction?.let { Text(it) }
                Text(stringResource(R.string.groups_expires, displayTime(request.expiresAt)))
                OpenRequestChat(request.id, request.conversationId, name, state.busy, chat)
                Button(onClick = { actions.decide(request, true) }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.approve.${request.id}")) {
                    Text(stringResource(R.string.groups_approve, name))
                }
                OutlinedButton(onClick = { actions.decide(request, false) }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.refuse.${request.id}")) {
                    Text(stringResource(R.string.groups_refuse, name))
                }
            }
        }
    }
}

@Composable
private fun Invite(group: Group, state: GroupsState, actions: GroupsActions) {
    Heading(R.string.groups_invite_heading)
    Text(stringResource(R.string.groups_invitee_hint))
    OutlinedTextField(state.invitee, actions::editInvitee, enabled = !state.busy, singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        label = { Text(stringResource(R.string.groups_invitee)) },
        modifier = Modifier.fillMaxWidth().testTag("groups.invitee"))
    val lookup = state.account?.let {
        stringResource(R.string.groups_lookup_found, it.handle?.let { handle -> "@$handle" } ?: shortDid(it.did))
    } ?: state.lookup?.let { stringResource(it) }
    lookup?.let { Text(it, Modifier.testTag("groups.lookup").semantics { liveRegion = LiveRegionMode.Polite }) }
    Text(stringResource(R.string.groups_invite_role))
    val role = state.inviteRole.takeIf { it in group.invitableRoles } ?: "member"
    ChoiceMenu(role, group.invitableRoles, { stringResource(roleText(it)) }, !state.busy, "groups.inviteRole",
        actions::chooseInviteRole)
    Button(onClick = actions::invite, enabled = !state.busy && state.account != null,
        modifier = Modifier.testTag("groups.invite")) { Text(stringResource(R.string.groups_invite)) }
}

/** Shown as text that cannot be selected, so the only way to copy it marks it as sensitive. */
@Composable
internal fun IssuedToken(state: GroupsState, issued: IssuedInvitation) {
    val context = LocalContext.current
    val label = stringResource(R.string.groups_token)
    Text(stringResource(R.string.groups_token_for, state.accountName(issued.inviteeDid)))
    Text(stringResource(R.string.groups_token_once))
    Text(issued.token, Modifier.testTag("groups.code"), style = MaterialTheme.typography.bodyLarge)
    OutlinedButton(onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(sensitiveClip(label, issued.token))
    }, modifier = Modifier.testTag("groups.copy")) { Text(stringResource(R.string.groups_copy)) }
}

/** The refusals of changes to other people. Null leaves the sentence to the rest of the screen. */
@StringRes
internal fun adminFailureText(area: GroupsArea, code: String): Int? = when (code) {
    "GROUP_OWNER_REQUIRED" -> R.string.groups_owner_required
    "GROUP_MODERATOR_REQUIRED" -> R.string.groups_moderator_required
    "GROUP_ROLE_FORBIDDEN" ->
        if (area == GroupsArea.INVITE) R.string.groups_invite_moderator_forbidden else R.string.groups_role_forbidden
    "INVALID_GROUP_ROLE" -> R.string.groups_owner_role_fixed
    "GROUP_MEMBER_NOT_FOUND" -> R.string.groups_member_gone
    "GROUP_INVITATION_PENDING" -> R.string.groups_invite_pending
    else -> when (area) {
        GroupsArea.INVITE -> when (code) {
            "ALREADY_GROUP_MEMBER" -> R.string.groups_invite_member_already
            "INVALID_GROUP_INVITATION", "GROUP_PARTICIPANTS_BLOCKED" -> R.string.groups_invite_refused
            // The server answers these for this member's account and for the invited one.
            "ACCOUNT_DEACTIVATED", "ACCOUNT_MODERATED" -> R.string.groups_invite_account
            "REQUEST_NOT_VISIBLE" -> R.string.groups_linked_required
            else -> null
        }
        GroupsArea.OUTGOING -> R.string.groups_invitation_gone.takeIf { code == "GROUP_INVITATION_NOT_FOUND" }
        GroupsArea.REQUESTS -> when (code) {
            "GROUP_NOT_FOUND" -> R.string.groups_request_unavailable
            "REQUEST_NOT_VISIBLE" -> R.string.groups_linked_required
            else -> null
        }
        else -> null
    }
}
