package org.example.patchwork.shell.notifications

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.openWebsite
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayTime

/** One for the member, shared by the screen and the number in the Account tab. */
@Composable
fun notificationsModel(member: Member): NotificationsViewModel =
    viewModel(viewModelStoreOwner = member) { NotificationsViewModel(NotificationsApi(member.api), member.did) }

val notificationsScreen = MemberScreen("notifications", R.string.notifications_title, note = { member ->
    notificationsModel(member).state.unread?.takeIf { it > 0 }?.let { stringResource(R.string.notifications_unread, it) }
}) { member -> NotificationsScreen(member) }

@Composable
private fun NotificationsScreen(member: Member) {
    val context = LocalContext.current
    val links = LocalMemberLinks.current
    val model = notificationsModel(member)
    val phone = remember { pushInstallation(context) }
    var channels by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (links.notification == null) model.reload() }
    LaunchedEffect(links.notification, model.state.busy) {
        val tapped = links.notification
        if (tapped?.notification == null || model.state.busy) return@LaunchedEffect
        channels = false
        links.arrived()
        model.tapped(tapped.notification, tapped.did)
    }
    LaunchedEffect(model.target) {
        model.target?.let {
            model.target = null
            links.go(it)
        }
    }
    if (!channels) {
        TextButton(onClick = { channels = true }, modifier = Modifier.testTag("notifications.channels")) {
            Text(stringResource(R.string.notifications_channels))
        }
        NotificationsPanel(model.state, model) { path -> openWebsite(context, BuildConfig.WEB_ORIGIN, path) }
        return
    }
    BackHandler { channels = false }
    TextButton(onClick = { channels = false }, modifier = Modifier.testTag("notifications.back")) {
        Text(stringResource(R.string.notifications_back))
    }
    val settings = viewModel { ChannelsViewModel(NotificationsApi(member.api), member.did, phone) }
    LaunchedEffect(settings) { settings.reload() }
    LifecycleResumeEffect(settings) {
        settings.look()
        onPauseOrDispose {}
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        settings.answered(granted, Build.VERSION.SDK_INT >= 33 &&
            context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true)
    }
    ChannelsPanel(settings.state, settings, turnOn = {
        // Android asks only here, after the member pressed the button.
        if (!settings.turnOn()) {
            if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else settings.answered(granted = false, canAskAgain = false)
        }
    }, openSettings = {
        context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    })
}

private val filterLabels = mapOf(NotificationFilter.ACTIVE to R.string.notifications_filter_active,
    NotificationFilter.UNREAD to R.string.notifications_filter_unread, NotificationFilter.READ to R.string.notifications_filter_read,
    NotificationFilter.ARCHIVED to R.string.notifications_filter_archived)

@Composable
fun NotificationsPanel(state: NotificationsState, actions: NotificationsActions, website: (String) -> Unit = {}) {
    val idle = !state.busy
    state.notice?.let { Status(it, "notifications.notice") }
    state.website?.let { path ->
        OutlinedButton(onClick = { website(path) }, modifier = Modifier.testTag("notifications.website")) {
            Text(stringResource(R.string.notifications_open_website))
        }
    }
    state.failure?.let { Status(it, "notifications.error") }
    state.unread?.let { Text(stringResource(R.string.notifications_counts, it, state.total), Modifier.testTag("notifications.counts")) }
    ChoiceMenu(state.filter, NotificationFilter.entries, { stringResource(filterLabels.getValue(it)) }, idle,
        "notifications.filter", actions::filter)
    OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("notifications.refresh")) {
        Text(stringResource(R.string.notifications_refresh))
    }
    if ((state.unread ?: 0) > 0) OutlinedButton(onClick = actions::markAllRead, enabled = idle,
        modifier = Modifier.testTag("notifications.readAll")) { Text(stringResource(R.string.notifications_mark_all)) }
    if (state.busy) Status(R.string.notifications_loading, "notifications.loading")
    val items = state.items ?: return
    if (items.isEmpty() && idle) Text(stringResource(R.string.notifications_none), Modifier.testTag("notifications.none"))
    items.forEach { item -> key(item.id) { NotificationCard(item, idle, actions) } }
    if (state.next != null) OutlinedButton(onClick = actions::more, enabled = idle, modifier = Modifier.testTag("notifications.more")) {
        Text(stringResource(R.string.notifications_more))
    }
}

@Composable
private fun NotificationCard(item: MemberNotification, idle: Boolean, actions: NotificationsActions) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("notification.${item.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Text(item.body)
            Text(stringResource(if (item.read) R.string.notifications_state_read else R.string.notifications_state_unread,
                displayTime(item.createdAt)), style = MaterialTheme.typography.bodySmall)
            if (item.path != null) Button(onClick = { actions.open(item) }, enabled = idle,
                modifier = Modifier.testTag("notification.open")) { Text(stringResource(R.string.notifications_open)) }
            if (!item.archived) {
                TextButton(onClick = { actions.mark(item, !item.read) }, enabled = idle, modifier = Modifier.testTag("notification.mark")) {
                    Text(stringResource(if (item.read) R.string.notifications_mark_unread else R.string.notifications_mark_read))
                }
                TextButton(onClick = { actions.archive(item) }, enabled = idle, modifier = Modifier.testTag("notification.archive")) {
                    Text(stringResource(R.string.notifications_archive))
                }
            }
        }
    }
}

@Composable
fun ChannelsPanel(state: ChannelsState, actions: ChannelsActions, turnOn: () -> Unit, openSettings: () -> Unit) {
    val idle = !state.busy
    Text(stringResource(R.string.notifications_privacy))
    if (state.busy) Status(R.string.notifications_loading, "channels.loading")
    state.failure?.let {
        Status(it, "channels.error")
        OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("channels.refresh")) {
            Text(stringResource(R.string.notifications_refresh))
        }
    }
    Heading(R.string.notifications_phone)
    state.phoneNotice?.let { Status(it, "channels.phone.notice") }
    ThisPhone(state, actions, idle, turnOn, openSettings)
    Heading(R.string.notifications_email)
    state.emailNotice?.let { Status(it, "channels.email.notice") }
    state.channels?.let { Email(it, state, actions, idle) }
}

@Composable
private fun ThisPhone(state: ChannelsState, actions: ChannelsActions, idle: Boolean, turnOn: () -> Unit, openSettings: () -> Unit) {
    val phone = state.phone ?: return
    Text(stringResource(when (phone) {
        PhoneStatus.NOT_IN_BUILD -> R.string.notifications_phone_not_in_build
        PhoneStatus.NO_SERVICES -> R.string.notifications_phone_no_services
        PhoneStatus.OFF -> R.string.notifications_phone_off
        PhoneStatus.ON -> R.string.notifications_phone_on
        PhoneStatus.UNCONFIRMED -> R.string.notifications_phone_unconfirmed
        PhoneStatus.NOT_SENT -> R.string.notifications_phone_not_sent
        PhoneStatus.HELD_BACK -> R.string.notifications_phone_held_back
    }), Modifier.testTag("channels.phone"))
    state.refused?.let {
        Status(if (it == Permission.DENIED) R.string.notifications_permission_denied else R.string.notifications_permission_blocked,
            "channels.phone.refused")
    }
    if (phone == PhoneStatus.OFF) {
        Text(stringResource(R.string.notifications_phone_explained))
        Button(onClick = turnOn, enabled = idle, modifier = Modifier.testTag("channels.phone.on")) {
            Text(stringResource(R.string.notifications_phone_turn_on))
        }
    }
    if (phone == PhoneStatus.HELD_BACK || state.refused == Permission.BLOCKED) OutlinedButton(onClick = openSettings,
        modifier = Modifier.testTag("channels.phone.settings")) { Text(stringResource(R.string.notifications_phone_settings)) }
    if (phone == PhoneStatus.UNCONFIRMED) OutlinedButton(onClick = actions::retry, enabled = idle,
        modifier = Modifier.testTag("channels.phone.retry")) { Text(stringResource(R.string.notifications_phone_retry)) }
    if (phone in setOf(PhoneStatus.ON, PhoneStatus.UNCONFIRMED, PhoneStatus.NOT_SENT, PhoneStatus.HELD_BACK))
        OutlinedButton(onClick = actions::turnOff, enabled = idle, modifier = Modifier.testTag("channels.phone.off")) {
            Text(stringResource(R.string.notifications_phone_turn_off))
        }
}

@Composable
private fun Email(channels: Channels, state: ChannelsState, actions: ChannelsActions, idle: Boolean) {
    if (channels.address != null) {
        Text(channels.address, Modifier.testTag("channels.email.address"))
        Text(stringResource(when {
            !channels.verified -> R.string.notifications_email_unverified
            channels.email -> R.string.notifications_email_verified
            else -> R.string.notifications_email_off
        }), Modifier.testTag("channels.email.state"))
        if (!channels.verified) {
            Text(stringResource(R.string.notifications_code_help))
            OutlinedTextField(state.code, actions::editCode, enabled = idle, singleLine = true,
                label = { Text(stringResource(R.string.notifications_code)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("channels.email.code"))
            Button(onClick = actions::confirmEmail, enabled = idle && state.code.isNotBlank(),
                modifier = Modifier.testTag("channels.email.confirm")) { Text(stringResource(R.string.notifications_code_confirm)) }
        }
        OutlinedButton(onClick = actions::removeEmail, enabled = idle, modifier = Modifier.testTag("channels.email.remove")) {
            Text(stringResource(R.string.notifications_email_disable))
        }
    } else Text(stringResource(R.string.notifications_email_none))
    OutlinedTextField(state.email, actions::editEmail, enabled = idle, singleLine = true,
        label = { Text(stringResource(if (channels.address == null) R.string.notifications_email_address
            else R.string.notifications_email_other)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("channels.email.field"))
    Button(onClick = actions::addEmail, enabled = idle && state.email.isNotBlank(),
        modifier = Modifier.testTag("channels.email.add")) { Text(stringResource(R.string.notifications_email_send)) }
}

/** On the sign-in form: a session that ran out does not stop notifications, so the person can do it here. */
@Composable
fun PhoneStillOn(phone: PushInstallation, stop: () -> Unit) {
    if (!phone.listening) return
    Text(stringResource(R.string.notifications_still_on), Modifier.testTag("notifications.stillOn"))
    OutlinedButton(onClick = stop, modifier = Modifier.testTag("notifications.stop")) {
        Text(stringResource(R.string.notifications_phone_turn_off))
    }
}

@Composable
private fun Status(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}
