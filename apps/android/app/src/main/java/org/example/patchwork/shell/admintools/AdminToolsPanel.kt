package org.example.patchwork.shell.admintools

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthViewModel
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.listing.PhoneApps
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.moderation.DeviceLock
import org.example.patchwork.shell.moderation.Fact
import org.example.patchwork.shell.moderation.Message
import org.example.patchwork.shell.moderation.PhoneLock
import org.example.patchwork.shell.moderation.Question
import org.example.patchwork.shell.moderation.Subheading
import org.example.patchwork.shell.organizations.sensitiveClip
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayDate
import org.example.patchwork.shell.ui.displayTime

val invitationsScreen = MemberScreen("invitations", R.string.invites_title, { it.administers }) { member ->
    val context = LocalContext.current
    InvitationsScreen(member, remember(context) { PhoneLock(context) }, remember(context) { PhoneApps(context) }::perform)
}

val donationsScreen = MemberScreen("donations", R.string.donations_title, { it.moderates }) { member ->
    val context = LocalContext.current
    DonationsScreen(member, remember(context) { PhoneLock(context) })
}

@Composable
fun InvitationsScreen(member: Member, lock: DeviceLock, share: (ListingAction) -> Boolean) {
    val model = adminTool(member, "invitations", member.administers) { invitations() }
    val state = model.state
    ToolColumn {
        if (state.denied) return@ToolColumn Message(stringResource(R.string.invites_denied), "invitations.denied")
        Text(stringResource(R.string.invites_help))
        val secure = screenLock(lock)
        Status(state, model, "invitations")
        state.secret?.let { NewAddress(it, R.string.invites_created, R.string.invites_title, "invitations", share) }
        if (state.failure in offCodes) return@ToolColumn
        Subheading(R.string.invites_create_heading)
        Text(stringResource(R.string.invites_valid_for))
        ChoiceMenu(state.form.hours, listOf(1, 24, 168, 720), { stringResource(hoursLabel(it)) }, state.ready, "invitations.hours",
            stringResource(R.string.invites_valid_for)) { model.edit { copy(hours = it) } }
        Button(onClick = { model.ask(CreateInvitation(state.form.hours)) }, enabled = state.ready && secure,
            modifier = Modifier.testTag("invitations.create")) { Text(stringResource(R.string.invites_create)) }
        Subheading(R.string.invites_recent)
        Entries(state, R.string.invites_none, "invitations") { index, item ->
            item as Invitation
            val expires = displayTime(item.expiresAt)
            Text(stringResource(item.status.label), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.invites_expires, expires))
            Text(pluralStringResource(R.plurals.invites_signups, item.signups, item.signups))
            if (item.open) RevokeButton(R.string.invites_revoke, stringResource(R.string.invites_revoke_named, expires),
                "invitations.revoke.$index", state.ready && secure) { model.ask(Revoke(item)) }
        }
    }
    ActQuestion(state, model, lock, "invitations")
}

@Composable
fun DonationsScreen(member: Member, lock: DeviceLock) {
    val model = adminTool(member, "donations", member.moderates) { recipients() }
    val state = model.state
    ToolColumn {
        if (state.denied) return@ToolColumn Message(stringResource(R.string.moderation_denied), "donations.denied")
        Text(stringResource(R.string.donations_help))
        val secure = screenLock(lock)
        Status(state, model, "donations")
        if (state.form.target != null) DecisionForm(state, state.form.target, model, secure)
        else Entries(state, R.string.donations_none, "donations") { index, item ->
            item as Recipient
            RecipientFacts(item)
            // Nothing can be decided about a state from a newer server.
            if (item.status == DonationStatus.SUSPENDED || item.status == DonationStatus.ACTIVE || item.status == DonationStatus.ONBOARDING)
                OutlinedButton(onClick = { model.choose(item) }, enabled = state.ready && secure,
                    modifier = Modifier.testTag("donations.choose.$index")) {
                    Text(stringResource(if (item.status == DonationStatus.SUSPENDED) R.string.donations_restore else R.string.donations_suspend, item.name))
                }
        }
    }
    ActQuestion(state, model, lock, "donations")
}

/** For reviewers, on the page of a listing that no organization manages. Nothing is read before it is opened. */
@Composable
fun ProviderLinks(uri: String, claimStatus: String) {
    val auth: AuthViewModel = viewModel()
    val member = auth.member ?: return
    if (claimStatus != "unclaimed" || !member.moderates || auth.state.phase != AuthPhase.READY) return
    val context = LocalContext.current
    ProviderLinkSection(member, uri, remember(context) { PhoneLock(context) }, remember(context) { PhoneApps(context) }::perform)
}

@Composable
fun ProviderLinkSection(member: Member, uri: String, lock: DeviceLock, share: (ListingAction) -> Boolean) {
    var opened by rememberSaveable(uri) { mutableStateOf(false) }
    if (!opened) return OutlinedButton(onClick = { opened = true }, modifier = Modifier.fillMaxWidth().testTag("provider.open")) {
        Text(stringResource(R.string.provider_title))
    }
    val model = adminTool(member, "provider $uri", member.moderates) { links(uri) }
    val state = model.state
    ToolColumn {
        Subheading(R.string.provider_title)
        if (state.denied) return@ToolColumn Message(stringResource(R.string.moderation_denied), "provider.denied")
        Text(stringResource(R.string.provider_help))
        val secure = screenLock(lock)
        Status(state, model, "provider")
        state.secret?.let { NewAddress(it, R.string.provider_created, R.string.provider_title, "provider", share) }
        val form = state.form
        val recipientWrong = form.recipient.isNotEmpty() && !form.recipientValid
        // No rememberSaveable: what is typed stays in the view model.
        OutlinedTextField(form.recipient, { model.edit { copy(recipient = it) } }, enabled = !state.sending, isError = recipientWrong,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            label = { Text(stringResource(R.string.provider_recipient)) },
            supportingText = { Text(stringResource(R.string.provider_recipient_limit)) },
            modifier = Modifier.fillMaxWidth().testTag("provider.recipient"))
        val pageWrong = form.page.isNotEmpty() && !form.pageValid
        OutlinedTextField(form.page, { model.edit { copy(page = it) } }, enabled = !state.sending, isError = pageWrong,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            label = { Text(stringResource(R.string.provider_page)) },
            supportingText = if (pageWrong) ({ Text(stringResource(R.string.provider_page_invalid)) }) else null,
            modifier = Modifier.fillMaxWidth().testTag("provider.page"))
        Button(onClick = { model.ask(CreateLink(uri, form.recipient.trimmed(), form.page.trimmed())) },
            enabled = state.ready && secure && form.recipientValid && form.pageValid, modifier = Modifier.testTag("provider.create")) {
            Text(stringResource(R.string.provider_create))
        }
        Subheading(R.string.provider_made)
        Entries(state, R.string.provider_none, "provider") { index, item ->
            item as ProviderLink
            Text(item.recipient, style = MaterialTheme.typography.titleSmall)
            Text(item.page)
            Text(stringResource(item.status.label))
            Text(stringResource(R.string.provider_dates, displayDate(item.createdAt), displayDate(item.expiresAt)))
            if (item.open) RevokeButton(R.string.provider_revoke, stringResource(R.string.provider_revoke_named, item.recipient),
                "provider.revoke.$index", state.ready && secure) { model.ask(Revoke(item)) }
        }
    }
    ActQuestion(state, model, lock, "provider")
}

// ---- What the three have in common

/** Kept with the member, so signing out clears it. The window is left out of screenshots while this is on screen. */
@Composable
private fun adminTool(member: Member, key: String, allowed: Boolean, list: AdminToolsApi.() -> List<AdminItem>): AdminToolViewModel {
    val context = LocalContext.current
    val model: AdminToolViewModel = viewModel(viewModelStoreOwner = member, key = key) {
        AdminToolViewModel(AdminToolsApi(member.api, BuildConfig.WEB_ORIGIN), list = list)
    }
    LaunchedEffect(model, allowed) { if (allowed) model.start() else model.deny() }
    DisposableEffect(model) { onDispose { if (context.activity()?.isChangingConfigurations != true) model.leave() } }
    SecureWindow()
    return model
}

@Composable
private fun ToolColumn(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

/** Whether the phone has a screen lock, which every change here needs, and help when it has none. */
@Composable
private fun screenLock(lock: DeviceLock): Boolean {
    var secure by remember(lock) { mutableStateOf(lock.secure) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { secure = lock.secure }
    if (!secure) Text(stringResource(R.string.review_no_lock), Modifier.testTag("admin.noLock"))
    return secure
}

@Composable
private fun Status(state: AdminState, model: AdminToolViewModel, tag: String) {
    // A new address announces itself.
    state.notice?.takeUnless { it == AdminNotice.DONE && state.act is Create }?.let { Message(noticeText(it, state), "$tag.notice") }
    state.failure?.let {
        Message(stringResource(failureText(it)), "$tag.failure")
        if (state.items != null) Text(stringResource(R.string.review_list_old))
    }
    OutlinedButton(onClick = model::refresh, enabled = !state.loading && !state.sending, modifier = Modifier.testTag("$tag.refresh")) {
        Text(stringResource(if (state.loading) R.string.moderation_loading else R.string.review_refresh))
    }
}

/** Shown as text that cannot be selected, so the only way to copy it marks it as sensitive. */
@Composable
private fun NewAddress(secret: Secret, @StringRes title: Int, @StringRes shareTitle: Int, tag: String, share: (ListingAction) -> Boolean) {
    val context = LocalContext.current
    val label = stringResource(shareTitle)
    var notShared by remember(secret) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Message(stringResource(title), "$tag.created")
            Text(secret.url, Modifier.testTag("$tag.secret"), style = MaterialTheme.typography.bodyLarge)
            Button(onClick = { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(sensitiveClip(label, secret.url)) },
                modifier = Modifier.testTag("$tag.copy")) { Text(stringResource(R.string.admin_copy)) }
            OutlinedButton(onClick = { notShared = !share(ListingAction.Share(label, secret.url)) },
                modifier = Modifier.testTag("$tag.share")) { Text(stringResource(R.string.admin_share)) }
            if (notShared) Message(stringResource(R.string.admin_not_shared), "$tag.notShared")
        }
    }
}

@Composable
private fun Entries(state: AdminState, @StringRes none: Int, tag: String, entry: @Composable ColumnScope.(Int, AdminItem) -> Unit) {
    val items = state.items ?: return
    if (items.isEmpty()) Message(stringResource(none), "$tag.empty")
    items.forEachIndexed { index, item ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("$tag.item.$index")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.id in state.fresh) Text(stringResource(R.string.admin_new), Modifier.testTag("$tag.new.$index"),
                    style = MaterialTheme.typography.titleSmall)
                entry(index, item)
            }
        }
    }
}

@Composable
private fun RevokeButton(@StringRes text: Int, describe: String, tag: String, enabled: Boolean, ask: () -> Unit) =
    OutlinedButton(onClick = ask, enabled = enabled, modifier = Modifier.testTag(tag).semantics { contentDescription = describe }) {
        Text(stringResource(text))
    }

@Composable
private fun RecipientFacts(item: Recipient) {
    Text(item.name, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(item.status.label))
    Fact(R.string.donations_gifts, item.monthlyGifts.toString())
    item.reason?.let { Fact(R.string.donations_reason_now, it) }
    Fact(R.string.donations_updated, displayDate(item.updatedAt))
}

/** The reason for one decision, with the organization as it was read when this opened. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DecisionForm(state: AdminState, target: Recipient, model: AdminToolViewModel, secure: Boolean) {
    val writing = !state.sending && state.lost == null
    BackHandler(enabled = writing, onBack = model::putBack)
    // The list may have been scrolled far down.
    val top = remember { BringIntoViewRequester() }
    LaunchedEffect(target.id) { top.bringIntoView() }
    TextButton(onClick = model::putBack, enabled = writing, modifier = Modifier.bringIntoViewRequester(top).testTag("donations.back")) {
        Text(stringResource(R.string.donations_back))
    }
    Subheading(if (target.status == DonationStatus.SUSPENDED) R.string.donations_restore_question else R.string.donations_suspend_question)
    RecipientFacts(target)
    OutlinedTextField(state.form.reason, { model.edit { copy(reason = it) } }, enabled = writing, minLines = 2,
        isError = state.form.reason.isNotEmpty() && !state.form.reasonValid,
        label = { Text(stringResource(R.string.donations_reason)) },
        supportingText = { Text(stringResource(R.string.donations_reason_limit, AdminForm.MAX_REASON)) },
        modifier = Modifier.fillMaxWidth().testTag("donations.reason"))
    Button(onClick = { state.form.decision?.let(model::ask) }, enabled = state.ready && secure && state.form.reasonValid,
        modifier = Modifier.testTag("donations.continue")) { Text(stringResource(R.string.donations_continue)) }
}

@Composable
private fun ActQuestion(state: AdminState, model: AdminToolViewModel, lock: DeviceLock, tag: String) {
    val act = state.asking ?: return
    val (title, yes, effect) = when (act) {
        is CreateInvitation -> Triple(R.string.invites_create_question, R.string.invites_create, R.string.invites_create_effect)
        is CreateLink -> Triple(R.string.provider_create_question, R.string.provider_create, R.string.provider_create_effect)
        is Revoke -> if (act.item is Invitation) Triple(R.string.invites_revoke_question, R.string.invites_revoke, R.string.invites_revoke_effect)
            else Triple(R.string.provider_revoke_question, R.string.provider_revoke, R.string.provider_revoke_effect)
        is Suspend -> Triple(R.string.donations_suspend_question, R.string.donations_suspend_yes, R.string.donations_suspend_effect)
        is Restore -> Triple(R.string.donations_restore_question, R.string.donations_restore_yes, R.string.donations_restore_effect)
    }
    Question(title, "$tag.question", yes, state.sending, model::cancel, { model.confirm(lock) }) {
        when (act) {
            is CreateInvitation -> Fact(R.string.invites_valid_for, stringResource(hoursLabel(act.hours)))
            is CreateLink -> {
                Fact(R.string.provider_recipient, act.recipient)
                Fact(R.string.provider_page, act.page)
            }
            is Revoke -> when (val item = act.item) {
                is Invitation -> Text(stringResource(R.string.invites_expires, displayTime(item.expiresAt)))
                is ProviderLink -> Text(item.recipient)
                is Recipient -> Unit
            }
            is Suspend -> Decided(act.recipient, act.reason)
            is Restore -> Decided(act.recipient, act.reason)
        }
        Text(stringResource(effect), Modifier.testTag("$tag.question.effect"))
    }
}

@Composable
private fun Decided(recipient: Recipient, reason: String) {
    Text(recipient.name, style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.moderation_fact, stringResource(R.string.donations_gifts), recipient.monthlyGifts.toString()),
        Modifier.testTag("donations.question.gifts"))
    Fact(R.string.donations_reason, reason)
}

// ---- Words

@Composable
private fun noticeText(notice: AdminNotice, state: AdminState): String = when (notice) {
    AdminNotice.DONE -> when (val act = state.act) {
        is Revoke -> stringResource(if (act.item is Invitation) R.string.invites_revoke_done else R.string.provider_revoke_done)
        is Suspend -> stringResource(R.string.donations_suspend_done, act.recipient.name)
        is Restore -> stringResource(R.string.donations_restore_done, act.recipient.name)
        is Create, null -> ""
    }
    AdminNotice.ALREADY -> stringResource(R.string.donations_already, (state.act as? Suspend)?.recipient?.name.orEmpty())
    AdminNotice.CHANGED -> stringResource(R.string.donations_changed)
    AdminNotice.UNANSWERED -> stringResource(R.string.admin_unanswered)
    AdminNotice.MAYBE_MADE -> stringResource(R.string.admin_maybe_made)
    AdminNotice.NOT_YET -> stringResource(R.string.admin_not_yet)
    AdminNotice.UNSURE -> stringResource(R.string.admin_unsure)
    AdminNotice.REFUSED -> stringResource(refusalText(state.refusal.orEmpty()))
    AdminNotice.NO_SCREEN_LOCK -> stringResource(R.string.review_no_lock)
    AdminNotice.NOT_UNLOCKED -> stringResource(R.string.moderation_not_unlocked)
}

@StringRes
private fun failureText(code: String) = when (code) {
    "PAYMENTS_UNAVAILABLE" -> R.string.donations_off
    "SIGNUP_INVITATIONS_UNAVAILABLE" -> R.string.invites_off
    else -> memberFailureText(code)
}

@StringRes
private fun refusalText(code: String) = when (code) {
    in offCodes -> failureText(code)
    "SIGNUP_INVITATION_NOT_FOUND" -> R.string.invites_missing
    "RESOURCE_ALREADY_CLAIMED" -> R.string.provider_claimed
    "RESOURCE_NOT_FOUND" -> R.string.provider_unlisted
    "INVALID_LISTING_DETAILS" -> R.string.provider_invalid
    "PAYMENT_RECIPIENT_NOT_SUSPENDED" -> R.string.donations_not_suspended
    "PAYMENT_RECIPIENT_NOT_FOUND", "PAYMENT_RECIPIENT_CLOSED" -> R.string.donations_missing
    else -> R.string.moderation_refused
}

@StringRes
private fun hoursLabel(hours: Int) = when (hours) {
    1 -> R.string.invites_hour
    24 -> R.string.invites_day
    168 -> R.string.invites_week
    else -> R.string.invites_month
}

@get:StringRes
private val InvitationStatus.label get() = when (this) {
    InvitationStatus.ACTIVE -> R.string.invites_active
    InvitationStatus.EXPIRED -> R.string.invites_expired
    InvitationStatus.REVOKED -> R.string.invites_revoked
    InvitationStatus.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val LinkStatus.label get() = when (this) {
    LinkStatus.WAITING -> R.string.provider_waiting
    LinkStatus.CONFIRMED -> R.string.provider_confirmed
    LinkStatus.CORRECTED -> R.string.provider_corrected
    LinkStatus.REVOKED -> R.string.provider_revoked
    LinkStatus.EXPIRED -> R.string.provider_expired
    LinkStatus.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val DonationStatus.label get() = when (this) {
    DonationStatus.ONBOARDING -> R.string.donations_onboarding
    DonationStatus.ACTIVE -> R.string.donations_active
    DonationStatus.SUSPENDED -> R.string.donations_suspended
    DonationStatus.CLOSED -> R.string.donations_closed
    DonationStatus.UNKNOWN -> R.string.moderation_unknown
}
