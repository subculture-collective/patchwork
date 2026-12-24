package org.example.patchwork.shell.groups

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.ui.ChoiceMenu

/*
 * Creating groups, and creating and closing rooms and groups. What is offered follows the role the
 * server gave this member, and the server checks every change again. The server has no way to edit a
 * group or a room, so neither is offered.
 */

@Composable
internal fun NewGroup(state: GroupsState, actions: GroupsActions) {
    val form = state.newGroup
    if (form == null) {
        OutlinedButton(onClick = { actions.editGroup(GroupForm()) }, enabled = !state.busy,
            modifier = Modifier.testTag("groups.new")) { Text(stringResource(R.string.groups_create)) }
    } else {
        Heading(R.string.groups_create)
        Text(stringResource(R.string.groups_trust))
        Field(form.name, R.string.groups_name, R.string.groups_name_limit, "groups.name", !state.busy, singleLine = true) {
            actions.editGroup(form.copy(name = it))
        }
        Field(form.description, R.string.groups_description, R.string.groups_description_limit, "groups.description",
            !state.busy) { actions.editGroup(form.copy(description = it)) }
        Field(form.purpose, R.string.groups_purpose, R.string.groups_purpose_limit, "groups.purpose", !state.busy) {
            actions.editGroup(form.copy(purpose = it))
        }
        Text(stringResource(R.string.groups_visibility))
        ChoiceMenu(form.visibility, listOf("private", "public"), {
            stringResource(if (it == "public") R.string.groups_visibility_public else R.string.groups_visibility_private)
        }, !state.busy, "groups.visibility") { actions.editGroup(form.copy(visibility = it)) }
        RequestPicker(form.link, state, actions) { actions.editGroup(form.copy(link = it)) }
        Button(onClick = actions::createGroup, enabled = !state.busy && form.complete,
            modifier = Modifier.testTag("groups.create")) { Text(stringResource(R.string.groups_create)) }
        TextButton(onClick = { actions.editGroup(null) }, enabled = !state.busy,
            modifier = Modifier.testTag("groups.new.cancel")) { Text(stringResource(R.string.groups_cancel)) }
    }
    Notice(state, GroupsArea.NEW_GROUP)
}

/** The rooms of the open group and their state. */
@Composable
internal fun Rooms(group: Group, state: GroupsState, actions: GroupsActions, chat: (ChatTarget) -> Unit) {
    var closing by remember(group.id) { mutableStateOf<String?>(null) }
    Heading(R.string.groups_rooms)
    group.rooms.forEach { room ->
        Column(Modifier.fillMaxWidth().testTag("groups.room.${room.id}"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val notes = listOfNotNull(
                if (room.linked) stringResource(R.string.groups_linked) else null,
                if (room.status != "active") stringResource(statusText(room.status)) else null)
            Text((listOf(room.name) + notes).joinToString(" · "))
            if (group.status == "active" && room.status == "active") {
                OutlinedButton(onClick = { chat(ChatTarget.Room(room.id)) }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.chat.${room.id}")) {
                    Text(stringResource(R.string.chat_open_room, room.name))
                }
            }
            if (group.canModerate && room.status == "active") {
                OutlinedButton(onClick = { closing = room.id }, enabled = !state.busy,
                    modifier = Modifier.testTag("groups.closeRoom.${room.id}")) {
                    Text(stringResource(R.string.groups_close_room, room.name))
                }
            }
        }
    }
    Notice(state, GroupsArea.ROOM_CLOSE)
    if (group.canModerate) NewRoom(state, actions)
    Notice(state, GroupsArea.NEW_ROOM)
    // Asked only while it is still allowed, so a change read meanwhile closes the question.
    val room = group.rooms.find { it.id == closing && it.status == "active" }
    if (room != null && group.canModerate) Confirmation("closeRoom", stringResource(R.string.groups_close_title, room.name),
        R.string.groups_close_room_warning, R.string.groups_close_room_confirm, state.busy, { closing = null }) {
        actions.closeRoom(room)
    }
}

@Composable
private fun NewRoom(state: GroupsState, actions: GroupsActions) {
    val form = state.newRoom
    if (form == null) {
        OutlinedButton(onClick = { actions.editRoom(RoomForm()) }, enabled = !state.busy,
            modifier = Modifier.testTag("groups.newRoom")) { Text(stringResource(R.string.groups_create_room)) }
        return
    }
    Heading(R.string.groups_create_room)
    Field(form.name, R.string.groups_room_name, R.string.groups_name_limit, "groups.roomName", !state.busy,
        singleLine = true) { actions.editRoom(form.copy(name = it)) }
    RequestPicker(form.link, state, actions) { actions.editRoom(form.copy(link = it)) }
    Button(onClick = actions::createRoom, enabled = !state.busy && form.name.isNotBlank(),
        modifier = Modifier.testTag("groups.addRoom")) { Text(stringResource(R.string.groups_add_room)) }
    TextButton(onClick = { actions.editRoom(null) }, enabled = !state.busy,
        modifier = Modifier.testTag("groups.newRoom.cancel")) { Text(stringResource(R.string.groups_cancel)) }
}

@Composable
internal fun CloseGroup(group: Group, state: GroupsState, actions: GroupsActions) {
    var asking by remember(group.id) { mutableStateOf(false) }
    Notice(state, GroupsArea.GROUP_CLOSE)
    if (!group.canClose) return
    OutlinedButton(onClick = { asking = true }, enabled = !state.busy, modifier = Modifier.testTag("groups.close")) {
        Text(stringResource(R.string.groups_close))
    }
    if (asking) Confirmation("close", stringResource(R.string.groups_close_title, group.name), R.string.groups_close_warning,
        R.string.groups_close, state.busy, { asking = false }) { actions.closeGroup() }
}

@Composable
private fun Field(value: String, @StringRes label: Int, @StringRes help: Int, tag: String, enabled: Boolean,
    singleLine: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, enabled = enabled, singleLine = singleLine, minLines = if (singleLine) 1 else 2,
        label = { Text(stringResource(label)) }, supportingText = { Text(stringResource(help)) },
        modifier = Modifier.fillMaxWidth().testTag(tag))
}

/** The optional request link, chosen only from what the server lists, with who will be able to see it. */
@Composable
private fun RequestPicker(link: String, state: GroupsState, actions: GroupsActions, choose: (String) -> Unit) {
    Text(stringResource(R.string.groups_linked_optional))
    Text(stringResource(R.string.groups_linked_help))
    val requests = state.linkable
    if (requests == null) {
        if (state.busy) Text(stringResource(R.string.groups_linkable_loading)) else {
            Text(stringResource(R.string.groups_linkable_failed), Modifier.testTag("groups.linkable.failed"))
            OutlinedButton(onClick = actions::loadLinkable, modifier = Modifier.testTag("groups.linkable.retry")) {
                Text(stringResource(R.string.groups_linkable_retry))
            }
        }
        return
    }
    ChoiceMenu(link, listOf("") + requests.map { it.uri }, { uri ->
        val request = requests.find { it.uri == uri }
        if (request == null) stringResource(R.string.groups_not_linked) else listOfNotNull(
            request.title ?: stringResource(R.string.groups_untitled_request),
            when (request.role) {
                "requester" -> stringResource(R.string.groups_your_request)
                "helper" -> stringResource(R.string.groups_helping)
                else -> null
            }).joinToString(" · ")
    }, !state.busy, "groups.linkedRequest", choose)
}

/** The refusals of creating and closing. Null leaves the sentence to the rest of the screen. */
@StringRes
internal fun roomFailureText(area: GroupsArea, code: String): Int? = when (area) {
    GroupsArea.NEW_GROUP -> when (code) {
        "INVALID_GROUP" -> R.string.groups_invalid
        // Only a linked request can get either one while creating.
        "REQUEST_NOT_VISIBLE", "GROUP_PARTICIPANTS_BLOCKED" -> R.string.groups_link_refused
        else -> null
    }
    GroupsArea.NEW_ROOM -> when (code) {
        "INVALID_GROUP_ROOM" -> R.string.groups_room_invalid
        // The server answers either one when some member may not see the request.
        "REQUEST_NOT_VISIBLE", "GROUP_PARTICIPANTS_BLOCKED" -> R.string.groups_room_link_refused
        else -> null
    }
    GroupsArea.ROOM_CLOSE, GroupsArea.GROUP_CLOSE -> when (code) {
        "GROUP_ROOM_NOT_FOUND" -> R.string.groups_room_gone
        // The change may have been made although no answer arrived.
        "OFFLINE", "REQUEST_FAILED", "INVALID_RESPONSE" -> R.string.groups_close_unconfirmed
        else -> null
    }
    else -> null
}
