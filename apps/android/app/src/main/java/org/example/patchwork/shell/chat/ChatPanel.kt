package org.example.patchwork.shell.chat

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalView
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
import org.example.patchwork.shell.groups.shortDid
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.safety.BlockButton
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayTime

/** The member's one open conversation. A screen shows [ChatScreen] while this has a target. */
@Composable
fun chatModel(member: Member): ChatViewModel = viewModel { ChatViewModel(ChatApi(member.api, member.did)) }

@Composable
fun ChatScreen(model: ChatViewModel) {
    val activity = LocalView.current.context.activity()
    SecureWindow()
    BackHandler { model.close() }
    // Only while the conversation is in front of someone.
    LifecycleStartEffect(model, model.state.target) {
        model.watch()
        onStopOrDispose { model.rest() }
    }
    // Messages do not outlive their screen. Turning the phone only draws it again.
    DisposableEffect(model) {
        onDispose { if (activity?.isChangingConfigurations != true) model.close() }
    }
    ChatPanel(model.state, model)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatPanel(state: ChatState, actions: ChatActions) {
    TextButton(onClick = actions::close, modifier = Modifier.testTag("chat.back")) { Text(stringResource(R.string.shell_back)) }
    val conversation = state.conversation
    fun name(did: String) = state.handles[did]?.let { "@$it" } ?: shortDid(did)
    Text(conversation?.counterpart?.let { stringResource(R.string.chat_with, name(it)) }
        ?: conversation?.title ?: stringResource(R.string.chat_messages),
        Modifier.testTag("chat.title").semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    if (state.loading) Status(R.string.chat_loading, "chat.loading")
    state.failure?.let { Status(it, "chat.error") }
    OutlinedButton(onClick = actions::reload, modifier = Modifier.testTag("chat.refresh")) {
        Text(stringResource(R.string.inbox_refresh))
    }
    val messages = state.messages
    if (messages == null || conversation == null) return
    // Who can read this is said before anything is written.
    when (conversation.kind) {
        ChatKind.DIRECT -> null
        ChatKind.ROOM -> R.string.chat_room to R.string.chat_room_readers
        ChatKind.JOIN_REQUEST -> R.string.chat_application to R.string.groups_join_privacy
    }?.let { (kind, readers) ->
        Text(stringResource(kind), Modifier.testTag("chat.kind"), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(readers), Modifier.testTag("chat.readers"))
    }
    Text(stringResource(if (conversation.kind == ChatKind.JOIN_REQUEST) R.string.chat_application_trust else R.string.chat_trust),
        Modifier.testTag("chat.trust"))
    conversation.counterpart?.let { BlockButton(it, name(it)) }
    if (state.older != null) OutlinedButton(onClick = actions::older, enabled = !state.busy,
        modifier = Modifier.testTag("chat.older")) { Text(stringResource(R.string.chat_older)) }
    NoticeFor(OLDER, state)
    if (messages.isEmpty()) Text(stringResource(R.string.chat_none), Modifier.testTag("chat.none"))
    var asking by remember(conversation.id) { mutableStateOf<String?>(null) }
    messages.forEach { message ->
        key(message.id) {
            val place = remember { BringIntoViewRequester() }
            MessageCard(message, when {
                message.own -> stringResource(R.string.chat_you)
                // The server no longer names someone who closed their account.
                message.author == null -> stringResource(R.string.chat_someone)
                else -> name(message.author)
            }, conversation.kind != ChatKind.DIRECT, !state.busy, actions,
                Modifier.bringIntoViewRequester(place)) { asking = message.id }
            if (state.move?.message == message.id) LaunchedEffect(state.move) {
                withFrameNanos {} // Until it has been laid out.
                place.bringIntoView()
                actions.moved()
            }
            NoticeFor(message.id, state)
        }
    }
    if (state.arrived > 0) Text(pluralStringResource(R.plurals.chat_arrived, state.arrived, state.arrived),
        Modifier.testTag("chat.arrived").semantics { liveRegion = LiveRegionMode.Polite })
    if (state.stale) Status(R.string.chat_stale, "chat.stale")
    if (state.paused) Status(R.string.inbox_paused, "chat.paused")
    Composer(state, actions)
    // Asked only while the message is still there to act on.
    messages.find { it.id == asking && it.body != null }?.let { message ->
        Question(own = message.own, cancel = { asking = null }) {
            asking = null
            if (message.own) actions.remove(message) else actions.report(message)
        }
    }
}

@Composable
private fun Status(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun NoticeFor(about: String?, state: ChatState) {
    state.notice?.takeIf { it.about == about }?.let { Status(it.text, "chat.notice") }
}

/** Whether the end of this is on screen, so that all of it could be read. */
private fun LayoutCoordinates.endVisible(): Boolean {
    if (!isAttached || size.height == 0) return false
    val visible = boundsInWindow()
    return !visible.isEmpty && visible.bottom >= positionInWindow().y + size.height - 1
}

@Composable
private fun MessageCard(message: Message, from: String, shared: Boolean, idle: Boolean, actions: ChatActions,
    modifier: Modifier, ask: () -> Unit) {
    val time = displayTime(message.createdAt)
    OutlinedCard(modifier.fillMaxWidth().padding(start = if (message.own) 24.dp else 0.dp, end = if (message.own) 0.dp else 24.dp)
        .testTag("chat.message")) {
        Column(Modifier.padding(16.dp)) {
            // A screen reader hears one message at a time: who, what and when.
            Column(Modifier.fillMaxWidth().onGloballyPositioned { if (it.endVisible()) actions.shown(message) }
                .semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(from, style = MaterialTheme.typography.labelLarge)
                Text(message.body ?: stringResource(R.string.chat_message_removed))
                val receipt = when (message.receipt.takeIf { message.own }) {
                    "read" -> stringResource(if (shared) R.string.chat_read_all else R.string.chat_read)
                    "delivered" -> stringResource(R.string.chat_delivered)
                    else -> null
                }
                Text(listOfNotNull(time, receipt).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            }
            if (message.body != null) {
                val spoken = if (message.own) stringResource(R.string.chat_remove_for, time)
                    else stringResource(R.string.chat_report_for, from, time)
                TextButton(onClick = ask, enabled = idle, modifier = Modifier.testTag("chat.act")
                    .semantics { contentDescription = spoken }) {
                    Text(stringResource(if (message.own) R.string.chat_remove else R.string.chat_report))
                }
            }
        }
    }
}

@Composable
private fun Question(own: Boolean, cancel: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = cancel,
        title = { Text(stringResource(if (own) R.string.chat_remove_question else R.string.chat_report_question)) },
        text = {
            Text(stringResource(if (own) R.string.chat_remove_explained else R.string.chat_report_explained),
                Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            TextButton(onClick = confirm, modifier = Modifier.testTag("chat.confirm")) {
                Text(stringResource(if (own) R.string.chat_remove else R.string.chat_report))
            }
        },
        dismissButton = {
            TextButton(onClick = cancel, modifier = Modifier.testTag("chat.keep")) { Text(stringResource(R.string.inbox_go_back)) }
        })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Composer(state: ChatState, actions: ChatActions) {
    val outgoing = state.outgoing
    val place = remember { BringIntoViewRequester() }
    var typing by remember { mutableStateOf(false) }
    if (state.move != null && state.move.message == null) LaunchedEffect(state.move) {
        withFrameNanos {}
        place.bringIntoView()
        actions.moved()
    }
    // A message that arrives above must not push the text being written off the screen.
    LaunchedEffect(state.messages?.lastOrNull()?.id) {
        if (typing) {
            withFrameNanos {}
            place.bringIntoView()
        }
    }
    Text(stringResource(R.string.chat_readable), Modifier.testTag("chat.readable"))
    OutlinedTextField(outgoing.text, actions::write, readOnly = outgoing.sending, minLines = 2,
        label = { Text(stringResource(R.string.chat_message)) },
        supportingText = { Text(stringResource(R.string.chat_characters, outgoing.length)) },
        isError = outgoing.length > MESSAGE_LIMIT,
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(place).onFocusChanged { typing = it.isFocused }.testTag("chat.text"))
    if (outgoing.sending) Status(R.string.chat_sending, "chat.sending")
    else if (outgoing.unconfirmed) Status(R.string.chat_unconfirmed, "chat.unconfirmed")
    NoticeFor(null, state)
    Button(onClick = actions::send, enabled = outgoing.sendable, modifier = Modifier.testTag("chat.send")) {
        Text(stringResource(if (outgoing.unconfirmed) R.string.chat_retry else R.string.chat_send))
    }
}
