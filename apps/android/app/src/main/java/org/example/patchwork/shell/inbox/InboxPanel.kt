package org.example.patchwork.shell.inbox

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.chat.ChatScreen
import org.example.patchwork.shell.chat.ChatTarget
import org.example.patchwork.shell.chat.chatModel
import org.example.patchwork.shell.groups.shortDid
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.location.LocationScreen
import org.example.patchwork.shell.location.LocationTarget
import org.example.patchwork.shell.location.locationModel
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberScreens
import org.example.patchwork.shell.offers.OffersApi
import org.example.patchwork.shell.offers.offersScreen
import org.example.patchwork.shell.outcomes.OutcomeSection
import org.example.patchwork.shell.posting.myPostsScreen
import org.example.patchwork.shell.safety.BlockButton
import org.example.patchwork.shell.safety.ReportButton
import org.example.patchwork.shell.scheduling.SchedulingSection
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.displayTime

val inboxScreen = MemberScreen("inbox", R.string.inbox_title) { member ->
    val links = LocalMemberLinks.current
    val chat = chatModel(member)
    val location = locationModel(member)
    val model: InboxViewModel = viewModel {
        InboxViewModel(InboxApi(member.api, member.did), OffersApi(member.api, member.did))
    }
    LaunchedEffect(links.target) {
        val target = links.target
        if (target !is LinkTarget.Inbox && target !is LinkTarget.Scheduling && target !is LinkTarget.Chat) return@LaunchedEffect
        chat.close()
        location.close()
        // A time window is part of its connection here.
        model.open((target as? LinkTarget.Inbox)?.connection ?: (target as? LinkTarget.Scheduling)?.connection)
        if (target is LinkTarget.Chat) chat.open(ChatTarget.Conversation(target.conversation))
        links.arrived()
    }
    if (chat.state.target != null) {
        ChatScreen(chat)
        return@MemberScreen
    }
    if (location.target != null) {
        LocationScreen(location)
        return@MemberScreen
    }
    // Only while the screen is in front of someone.
    LifecycleStartEffect(model) {
        model.watch()
        onStopOrDispose { model.rest() }
    }
    BackHandler(enabled = model.state.open != null) { model.open(null) }
    InboxPanel(model.state, model) { place ->
        fun screen(id: String) = links.open(memberScreens.first { it.id == id })
        when (place) {
            is Place.Post -> links.openPost(place.uri)
            is Place.Arrangement -> model.open(place.id)
            is Place.Chat -> chat.open(place.target)
            is Place.Location -> location.open(place.target)
            Place.Offers -> links.open(offersScreen)
            Place.Posts -> links.open(myPostsScreen)
            Place.Groups -> screen("groups")
            Place.Organizations -> screen("organizations")
            Place.Website -> {}
        }
    }
}

private val entryTypes = mapOf("request" to R.string.inbox_type_request, "offer" to R.string.inbox_type_offer,
    "assignment" to R.string.inbox_type_assignment, "verification" to R.string.inbox_type_verification,
    "moderation" to R.string.inbox_type_moderation, "expiry" to R.string.inbox_type_expiry,
    "notification" to R.string.inbox_type_notification, "outcome" to R.string.inbox_type_outcome,
    "scheduling" to R.string.inbox_type_scheduling, "group" to R.string.inbox_type_group, "chat" to R.string.inbox_type_chat)
private val connectionStatus = mapOf("active" to R.string.inbox_status_active, "completed" to R.string.inbox_status_completed,
    "cancelled" to R.string.inbox_status_cancelled, "expired" to R.string.inbox_status_expired)

@Composable
fun InboxPanel(state: InboxState, actions: InboxActions, go: (Place) -> Unit) {
    val idle = !state.busy
    if (state.open != null) TextButton(onClick = { actions.open(null) }, modifier = Modifier.testTag("inbox.back")) {
        Text(stringResource(R.string.inbox_back))
    }
    state.notice?.let { Status(it, "inbox.notice") }
    if (state.busy || state.loading) Status(R.string.inbox_loading, "inbox.loading")
    state.loadFailure?.let { Status(it, "inbox.error") }
    OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("inbox.refresh")) {
        Text(stringResource(R.string.inbox_refresh))
    }
    if (state.paused) Status(R.string.inbox_paused, "inbox.paused")
    if (state.open != null) {
        val data = state.data ?: return
        val connection = data.arrangement(state.open)
        if (connection == null) Text(stringResource(R.string.inbox_gone), Modifier.testTag("inbox.gone"))
        else key(connection.id) { Arrangement(connection, state, data, idle, actions, go) }
        return
    }
    Link(R.string.offers_title, "inbox.offers") { go(Place.Offers) }
    Link(R.string.posts_title, "inbox.posts") { go(Place.Posts) }
    state.data?.let { Arrangements(it, go) }
    Heading(stringResource(R.string.inbox_activity))
    CheckRow(stringResource(R.string.inbox_unread_only), state.unreadOnly, "inbox.unreadOnly", idle, actions::unreadOnly)
    val data = state.data ?: return
    Text(pluralStringResource(R.plurals.inbox_unread, data.unread, data.unread), Modifier.testTag("inbox.unread"))
    if (data.entries.isEmpty()) Text(stringResource(if (state.unreadOnly) R.string.inbox_no_unread else R.string.inbox_no_activity),
        Modifier.testTag("inbox.empty"))
    data.entries.forEach { entry -> key(entry.id) { EntryCard(entry, data.place(entry), idle, actions, go) } }
    if (data.entries.size >= ENTRY_LIMIT) Text(stringResource(R.string.inbox_limit, ENTRY_LIMIT), Modifier.testTag("inbox.limit"))
}

@Composable
private fun Status(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Link(@StringRes text: Int, tag: String, go: () -> Unit) {
    OutlinedButton(onClick = go, modifier = Modifier.testTag(tag)) { Text(stringResource(text)) }
}

private fun Inbox.name(did: String) = handles[did]?.let { "@$it" } ?: shortDid(did)

/** What this member did: whose post it is, and whether help was offered or asked for. */
@StringRes
private fun part(connection: Connection): Int = when (connection.postType) {
    "request" -> if (connection.ownPost) R.string.inbox_your_request else R.string.inbox_you_offered
    "offer" -> if (connection.ownPost) R.string.inbox_your_offer else R.string.inbox_you_asked
    else -> if (connection.ownPost) R.string.inbox_your_post else R.string.inbox_you_answered
}

@Composable
private fun Summary(connection: Connection, data: Inbox) {
    Text(stringResource(connectionStatus[connection.status] ?: R.string.status_unknown))
    Text(stringResource(R.string.inbox_connected, data.name(connection.counterpart)))
    Text(stringResource(part(connection)))
}

@Composable
private fun Arrangements(data: Inbox, go: (Place) -> Unit) {
    Heading(stringResource(R.string.inbox_connections))
    if (data.arrangements.isEmpty()) Text(stringResource(R.string.inbox_no_connections), Modifier.testTag("inbox.connections.none"))
    data.arrangements.forEach { connection ->
        OutlinedCard(onClick = { go(Place.Arrangement(connection.id)) },
            modifier = Modifier.fillMaxWidth().testTag("inbox.connection")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Summary(connection, data) }
        }
    }
}

@Composable
private fun Arrangement(connection: Connection, state: InboxState, data: Inbox, idle: Boolean, actions: InboxActions,
    go: (Place) -> Unit) {
    var confirming by remember { mutableStateOf<Step?>(null) }
    val post = state.post?.takeIf { it.uri == connection.uri }
    Text(post?.title ?: stringResource(R.string.inbox_connection), Modifier.testTag("inbox.title").semantics { heading() },
        style = MaterialTheme.typography.headlineSmall)
    Summary(connection, data)
    Text(stringResource(R.string.inbox_accepted_on, displayTime(connection.acceptedAt)))
    connection.completedAt?.let { Text(stringResource(R.string.inbox_completed_on, displayTime(it))) }
    Link(R.string.inbox_open_post, "inbox.post") { go(Place.Post(connection.uri)) }
    when (connection.status) {
        "active" -> {
            Link(R.string.chat_open, "inbox.chat") { go(Place.Chat(ChatTarget.Connection(connection.id))) }
            Link(R.string.location_title, "inbox.location") {
                go(Place.Location(LocationTarget(connection.id, data.name(connection.counterpart))))
            }
            Button(onClick = { confirming = Step.COMPLETE }, enabled = idle, modifier = Modifier.testTag("inbox.complete")) {
                Text(stringResource(R.string.inbox_complete))
            }
            OutlinedButton(onClick = { confirming = Step.CANCEL }, enabled = idle, modifier = Modifier.testTag("inbox.cancel")) {
                Text(stringResource(R.string.inbox_cancel))
            }
        }
        "completed" -> OutcomeSection(connection.id, data)
        "cancelled", "expired" -> {}
        else -> Text(stringResource(R.string.inbox_unknown), Modifier.testTag("inbox.unknown"))
    }
    SchedulingSection(connection.id, connection.active, data)
    if (!connection.ownPost) ReportButton(connection.uri)
    BlockButton(connection.counterpart, data.name(connection.counterpart))
    val step = confirming?.takeIf { connection.active } ?: return
    val complete = step == Step.COMPLETE
    val yes = if (complete) R.string.inbox_complete else R.string.inbox_cancel
    AlertDialog(onDismissRequest = { confirming = null },
        title = { Text(stringResource(if (complete) R.string.inbox_complete_question else R.string.inbox_cancel_question)) },
        text = { Text(stringResource(if (complete) R.string.inbox_complete_explained else R.string.inbox_cancel_explained)) },
        confirmButton = {
            TextButton(onClick = { confirming = null; actions.change(connection, step) },
                modifier = Modifier.testTag("inbox.confirm")) { Text(stringResource(yes)) }
        },
        dismissButton = {
            TextButton(onClick = { confirming = null }, modifier = Modifier.testTag("inbox.keep")) {
                Text(stringResource(R.string.inbox_go_back))
            }
        })
}

@Composable
private fun EntryCard(entry: Entry, place: Place?, idle: Boolean, actions: InboxActions, go: (Place) -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("inbox.entry")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(entry.title, style = MaterialTheme.typography.titleMedium)
            Text(entry.summary)
            Text(stringResource(entryTypes[entry.type] ?: R.string.inbox_type_other), style = MaterialTheme.typography.bodySmall)
            Text(displayTime(entry.occurredAt), style = MaterialTheme.typography.bodySmall)
            if (entry.unread) Text(stringResource(R.string.inbox_new))
            when (place) {
                null -> {}
                Place.Website -> Text(stringResource(R.string.inbox_on_website), Modifier.testTag("inbox.website"))
                else -> {
                    val open = stringResource(when (place) {
                        is Place.Arrangement -> R.string.inbox_open_connection
                        is Place.Post -> R.string.inbox_open_post
                        is Place.Chat -> R.string.chat_open
                        Place.Groups -> R.string.inbox_open_groups
                        else -> R.string.inbox_open_organizations
                    })
                    val spoken = "$open: ${entry.title}"
                    OutlinedButton(onClick = { go(place) }, enabled = idle,
                        modifier = Modifier.testTag("inbox.open").semantics { contentDescription = spoken }) { Text(open) }
                }
            }
            if (entry.unread) {
                val spoken = stringResource(R.string.inbox_mark_read_for, entry.title)
                TextButton(onClick = { actions.markRead(entry) }, enabled = idle,
                    modifier = Modifier.testTag("inbox.read").semantics { contentDescription = spoken }) {
                    Text(stringResource(R.string.inbox_mark_read))
                }
            }
        }
    }
}
