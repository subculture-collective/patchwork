package org.example.patchwork.shell.moderation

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.SIGN_IN_AGAIN_SERVICE
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.safety.LocalRestrictions
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayTime

val moderationScreen = MemberScreen("moderation", R.string.moderation_title, { it.moderates }) { member ->
    val context = LocalContext.current
    ModerationScreen(member, remember(context) { PhoneLock(context) })
}

@Composable
fun ModerationScreen(member: Member, lock: DeviceLock) {
    val context = LocalContext.current
    val model: ModerationViewModel = viewModel { ModerationViewModel(ModerationApi(member.api)) }
    val moderates = member.moderates
    LaunchedEffect(model, moderates) { if (moderates) model.start() else model.deny() }
    DisposableEffect(model) { onDispose { if (context.activity()?.isChangingConfigurations != true) model.leave() } }
    SecureWindow()
    val state = model.state
    // Someone may have set up a screen lock in the phone's settings meanwhile.
    var secure by remember(lock) { mutableStateOf(lock.secure) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { secure = lock.secure }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            !moderates || state.denied -> Message(stringResource(R.string.moderation_denied), "moderation.denied")
            state.pausing -> PausePanel(model, member, lock, secure)
            state.open != null -> CasePanel(state.open, model, lock, secure)
            else -> QueuePanel(state, model)
        }
    }
}

@Composable
internal fun Heading(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)

@Composable
internal fun Subheading(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

/** Read out when it appears. */
@Composable
internal fun Message(text: String, tag: String) =
    Text(text, Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)

@Composable
private fun Failure(code: String, tag: String) =
    Message(stringResource(if (code == CASE_MISSING) R.string.moderation_case_gone else memberFailureText(code)), tag)

@Composable
private fun ScreenLockHelp(secure: Boolean) {
    if (!secure) Text(stringResource(R.string.moderation_no_lock), Modifier.testTag("moderation.noLock"))
}

// ---- The queue

@Composable
private fun QueuePanel(state: ModerationState, model: ModerationViewModel) {
    Text(stringResource(R.string.moderation_intro))
    Text(stringResource(R.string.moderation_target))
    Text(stringResource(R.string.outcomes_not_emergency))
    OutlinedButton(onClick = { model.showPause(true) }, modifier = Modifier.testTag("moderation.pause")) {
        Text(stringResource(R.string.moderation_pause_open))
    }
    Heading(stringResource(R.string.moderation_queue))
    val filters = state.filters
    Filter(R.string.moderation_status, filters.status, listOf(CaseStatus.QUEUED, CaseStatus.RESOLVED), { it.label },
        "moderation.status") { model.filter(filters.copy(status = it)) }
    Filter(R.string.moderation_priority, filters.priority, Priority.entries - Priority.UNKNOWN, { it.label },
        "moderation.priority") { model.filter(filters.copy(priority = it)) }
    Filter(R.string.moderation_appeal, filters.appeal, Appeal.entries - Appeal.UNKNOWN, { it.label },
        "moderation.appeal") { model.filter(filters.copy(appeal = it)) }
    Filter(R.string.moderation_type, filters.type, SubjectType.entries - SubjectType.UNKNOWN, { it.label },
        "moderation.type") { model.filter(filters.copy(type = it)) }
    OutlinedButton(onClick = model::loadQueue, enabled = !state.loading, modifier = Modifier.testTag("moderation.refresh")) {
        Text(stringResource(if (state.loading) R.string.moderation_loading else R.string.moderation_refresh))
    }
    state.failure?.let {
        Failure(it, "moderation.failure")
        if (state.queue != null) Text(stringResource(R.string.moderation_queue_old))
    }
    val found = state.queue?.filter(filters::match) ?: return
    if (found.isEmpty()) Message(stringResource(R.string.moderation_empty), "moderation.empty")
    else Message(pluralStringResource(R.plurals.moderation_count, found.size, found.size), "moderation.count")
    found.take(state.shown).forEachIndexed { index, case ->
        val name = case.name()
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                CaseFacts(case)
                val describe = stringResource(R.string.moderation_open_named, name)
                Button(onClick = { model.open(case) }, modifier = Modifier.testTag("moderation.open.$index")
                    .semantics { contentDescription = describe }) { Text(stringResource(R.string.moderation_open)) }
            }
        }
    }
    if (found.size > state.shown) OutlinedButton(onClick = model::showMore, modifier = Modifier.testTag("moderation.more")) {
        Text(stringResource(R.string.moderation_more, found.size - state.shown))
    }
}

@Composable
private fun <T : Any> Filter(@StringRes name: Int, selected: T?, choices: List<T>, label: (T) -> Int, tag: String, select: (T?) -> Unit) =
    ChoiceMenu(selected, listOf(null) + choices, {
        stringResource(R.string.moderation_filter, stringResource(name), stringResource(it?.let(label) ?: R.string.moderation_all))
    }, true, tag, select)

/** What the web console calls a case: the safe preview's label, if there is one. */
@Composable
private fun Case.name() = label ?: stringResource(R.string.moderation_unnamed)

@Composable
private fun CaseFacts(case: Case) {
    if (case.newEvidence) Text(stringResource(R.string.moderation_new_evidence), style = MaterialTheme.typography.titleSmall)
    Fact(R.string.moderation_priority, case.priority.label)
    Fact(R.string.moderation_type, case.type.label)
    Fact(R.string.moderation_status, case.state.status.label)
    Fact(R.string.moderation_visibility, case.state.visibility.label)
    Fact(R.string.moderation_appeal, case.state.appeal.label)
    Fact(R.string.moderation_origin, case.origin.label)
    if (case.reasons.isNotEmpty()) Fact(R.string.moderation_reasons, case.reasons.joinToString())
    Fact(R.string.moderation_subject, case.uri)
}

@Composable
private fun Fact(@StringRes name: Int, @StringRes value: Int) = Fact(name, stringResource(value))

@Composable
internal fun Fact(@StringRes name: Int, value: String) =
    Text(stringResource(R.string.moderation_fact, stringResource(name), value))

// ---- One case

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CasePanel(open: OpenCase, model: ModerationViewModel, lock: DeviceLock, secure: Boolean) {
    BackHandler(onBack = model::close)
    // The list may have been scrolled far down.
    val top = remember { BringIntoViewRequester() }
    LaunchedEffect(open.uri) { top.bringIntoView() }
    TextButton(onClick = model::close, modifier = Modifier.bringIntoViewRequester(top).testTag("moderation.close")) {
        Text(stringResource(R.string.moderation_back))
    }
    if (open.loading) Message(stringResource(R.string.moderation_loading), "moderation.case.loading")
    CaseMessage(open, model, lock)
    open.failure?.let { Failure(it, "moderation.case.failure") }
    val case = open.case
    if (case == null) Failure(CASE_MISSING, "moderation.case.gone")
    else {
        Heading(case.name())
        CaseFacts(case)
        Fact(R.string.moderation_reports, case.reports.toString())
        Fact(R.string.moderation_requested, displayTime(case.requestedAt))
        Fact(R.string.moderation_updated, displayTime(case.updatedAt))
    }
    OutlinedButton(onClick = model::lookAgain, enabled = !open.loading && !open.sending, modifier = Modifier.testTag("moderation.look")) {
        Text(stringResource(R.string.moderation_look_again))
    }
    if (case != null) CaseActions(open, case, model, secure)
    Subheading(R.string.moderation_audit)
    Text(stringResource(R.string.moderation_audit_kept))
    val audit = open.audit
    if (audit == null) { if (!open.loading) Text(stringResource(R.string.moderation_audit_unread)) }
    else if (audit.isEmpty()) Text(stringResource(R.string.moderation_audit_empty))
    else audit.forEach { entry -> OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Entry(entry) } } }
    if (open.asking != null && case != null) CaseQuestion(open, case, open.asking, model, lock)
}

@Composable
private fun CaseMessage(open: OpenCase, model: ModerationViewModel, lock: DeviceLock) {
    val notice = open.notice ?: return
    Message(stringResource(when (notice) {
        CaseNotice.RECORDED -> R.string.moderation_recorded
        CaseNotice.CHANGED -> R.string.moderation_changed
        CaseNotice.DECIDED_BY_OTHER -> R.string.moderation_decided_by_other
        CaseNotice.NEW_REPORT -> R.string.moderation_new_report
        CaseNotice.UNANSWERED -> if (open.resend) R.string.moderation_unanswered else R.string.moderation_unanswered_look
        CaseNotice.NOT_RECORDED -> R.string.moderation_not_recorded
        CaseNotice.REFUSED -> R.string.moderation_refused
        CaseNotice.NO_SCREEN_LOCK -> R.string.moderation_no_lock
        CaseNotice.NOT_UNLOCKED -> R.string.moderation_not_unlocked
    }), "moderation.notice.$notice")
    open.other?.let { OutlinedCard(Modifier.fillMaxWidth().testTag("moderation.other")) { Column(Modifier.padding(16.dp)) { Entry(it) } } }
    open.refusal?.let { Failure(it, "moderation.refusal") }
    if (open.unanswered != null && open.resend) Button(onClick = { model.sendAgain(lock) }, enabled = !open.sending && !open.loading,
        modifier = Modifier.testTag("moderation.sendAgain")) { Text(stringResource(R.string.moderation_send_again)) }
}

@Composable
private fun CaseActions(open: OpenCase, case: Case, model: ModerationViewModel, secure: Boolean) {
    Subheading(R.string.moderation_actions)
    ScreenLockHelp(secure || open.notice == CaseNotice.NO_SCREEN_LOCK)
    if (!case.state.known) {
        Text(stringResource(R.string.moderation_unknown_state), Modifier.testTag("moderation.unknownState"))
        return
    }
    // No rememberSaveable: what is written here is private.
    OutlinedTextField(open.reason, model::edit, enabled = !open.sending && open.unanswered == null, minLines = 2,
        label = { Text(stringResource(R.string.moderation_reason)) },
        supportingText = { Text(stringResource(R.string.moderation_reason_help)) },
        modifier = Modifier.fillMaxWidth().testTag("moderation.reason"))
    case.offered().forEach { action ->
        OutlinedButton(onClick = { model.ask(action) }, enabled = open.ready && open.reason.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("moderation.action.$action")) { Text(stringResource(action.label)) }
    }
}

@Composable
private fun Entry(entry: AuditEntry) {
    Text(stringResource(entry.action.label), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.moderation_by, if (entry.actor.startsWith("deactivated:")) stringResource(R.string.moderation_closed_account)
        else entry.actor))
    Text(displayTime(entry.at))
    Fact(R.string.moderation_reason_given, entry.reason)
    Changes(entry.before, entry.after)
}

/** Only what differs, as words: from what to what. */
@Composable
private fun Changes(before: CaseState, after: CaseState) {
    if (before.status != after.status) Change(R.string.moderation_status, before.status.label, after.status.label)
    if (before.visibility != after.visibility) Change(R.string.moderation_visibility, before.visibility.label, after.visibility.label)
    if (before.appeal != after.appeal) Change(R.string.moderation_appeal, before.appeal.label, after.appeal.label)
}

@Composable
private fun Change(@StringRes name: Int, @StringRes before: Int, @StringRes after: Int) =
    Text(stringResource(R.string.moderation_change, stringResource(name), stringResource(before), stringResource(after)))

@Composable
private fun CaseQuestion(open: OpenCase, case: Case, action: CaseAction, model: ModerationViewModel, lock: DeviceLock) =
    Question(R.string.moderation_question, "moderation.question", action.label, open.sending, model::cancel, { model.confirm(lock) }) {
        Text(stringResource(action.label), Modifier.testTag("moderation.question.action"), style = MaterialTheme.typography.titleMedium)
        Text(case.name(), Modifier.testTag("moderation.question.case"), style = MaterialTheme.typography.titleSmall)
        Fact(R.string.moderation_type, case.type.label)
        Fact(R.string.moderation_subject, case.uri)
        Text(stringResource(case.effect(action)), Modifier.testTag("moderation.question.effect"))
        case.state.after(action, case.newEvidence)?.let { Changes(case.state, it) }
        Fact(R.string.moderation_reason_given, open.reason.trim())
        Text(stringResource(R.string.moderation_question_kept))
    }

/** One question in a window that is left out of screenshots. */
@Composable
internal fun Question(@StringRes title: Int, tag: String, @StringRes yes: Int, sending: Boolean, cancel: () -> Unit,
    confirm: () -> Unit, content: @Composable ColumnScope.() -> Unit) = AlertDialog(onDismissRequest = cancel,
    properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
    title = { Text(stringResource(title)) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (sending) Message(stringResource(R.string.moderation_sending), "$tag.sending")
            content()
        }
    },
    confirmButton = {
        TextButton(onClick = confirm, enabled = !sending, modifier = Modifier.testTag("$tag.confirm")) { Text(stringResource(yes)) }
    },
    dismissButton = {
        TextButton(onClick = cancel, enabled = !sending, modifier = Modifier.testTag("$tag.cancel")) {
            Text(stringResource(R.string.moderation_cancel))
        }
    })

// ---- Pausing Patchwork

@Composable
private fun PausePanel(model: ModerationViewModel, member: Member, lock: DeviceLock, secure: Boolean) {
    val pause = model.pause
    val state = pause.state
    val service = state.service
    BackHandler { model.showPause(false) }
    // The notice above every screen should say the same as this one.
    val check = LocalRestrictions.current.check
    LaunchedEffect(service?.active) { if (service != null) check() }
    TextButton(onClick = { model.showPause(false) }, enabled = !state.working, modifier = Modifier.testTag("pause.back")) {
        Text(stringResource(R.string.moderation_back))
    }
    Heading(stringResource(R.string.moderation_pause_title))
    PauseMessage(state, member)
    Message(stringResource(when {
        state.loading -> R.string.moderation_pause_reading
        service == null -> R.string.moderation_pause_unread
        service.active -> R.string.moderation_pause_active
        else -> R.string.moderation_pause_running
    }), "pause.state")
    state.failure?.let { Failure(it, "pause.failure") }
    OutlinedButton(onClick = pause::load, enabled = !state.loading && !state.working, modifier = Modifier.testTag("pause.read")) {
        Text(stringResource(R.string.moderation_pause_read))
    }
    if (service == null) return
    if (service.active) {
        if (service.reasons.isNotEmpty()) Fact(R.string.moderation_reasons, service.reasons.map { stringResource(it.label) }.joinToString())
        Fact(R.string.moderation_pause_message, service.message)
        Fact(R.string.moderation_updated, displayTime(service.updatedAt))
    }
    if (service.override) {
        Text(stringResource(R.string.moderation_pause_override), Modifier.testTag("pause.override"))
        return
    }
    ScreenLockHelp(secure || state.notice == PauseNotice.NO_SCREEN_LOCK)
    // Said before anything is typed, because signing in again clears it.
    if (state.notice != PauseNotice.SIGN_IN_TOO_OLD && signInTooOld(member.signedInAt)) SignInAgain(R.string.moderation_pause_old_sign_in, member)
    if (service.active) {
        Text(stringResource(R.string.moderation_resume_help))
        Button(onClick = { pause.ask(PauseCommand.RESUME) }, enabled = !state.working, modifier = Modifier.testTag("pause.resume")) {
            Text(stringResource(R.string.moderation_resume))
        }
    } else PauseForm(state, pause)
    when (state.asking) {
        PauseCommand.PAUSE -> Question(R.string.moderation_pause_question, "pause.question", R.string.moderation_pause_confirm,
            state.working, pause::cancel, { pause.confirm(lock) }) {
            PauseEffects()
            Fact(R.string.moderation_reasons, state.reasons.sorted().map { stringResource(it.label) }.joinToString())
            Fact(R.string.moderation_pause_message, state.message.orEmpty().trim())
        }
        PauseCommand.RESUME -> Question(R.string.moderation_resume_question, "pause.question", R.string.moderation_resume,
            state.working, pause::cancel, { pause.confirm(lock) }) { Text(stringResource(R.string.moderation_resume_help)) }
        null -> {}
    }
}

/** True once the server would refuse this sign-in, by the phone's clock. The server decides. */
@Composable
private fun signInTooOld(signedInAt: Instant?): Boolean {
    val expiry = signInExpiry(signedInAt) ?: return false
    val old by produceState(Instant.now().isAfter(expiry), expiry) {
        val left = Duration.between(Instant.now(), expiry).toMillis()
        value = left < 0
        if (left >= 0) { delay(left + 1); value = true }
    }
    return old
}

@Composable
private fun SignInAgain(@StringRes text: Int, member: Member) {
    Message(stringResource(text), "pause.stepUp")
    Button(onClick = { member.session.signInAgain(SIGN_IN_AGAIN_SERVICE) }, modifier = Modifier.testTag("pause.signInAgain")) {
        Text(stringResource(R.string.moderation_sign_in))
    }
}

@Composable
private fun PauseMessage(state: PauseState, member: Member) {
    val notice = state.notice ?: return
    if (notice == PauseNotice.SIGN_IN_TOO_OLD) return SignInAgain(R.string.moderation_pause_step_up, member)
    Message(stringResource(when (notice) {
        PauseNotice.SENT -> R.string.moderation_pause_sent
        PauseNotice.UNCLEAR -> R.string.moderation_pause_unclear
        PauseNotice.OVERRIDE -> R.string.moderation_pause_override
        PauseNotice.NO_SCREEN_LOCK -> R.string.moderation_no_lock
        PauseNotice.NOT_UNLOCKED -> R.string.moderation_not_unlocked
        else -> R.string.moderation_refused
    }), "pause.notice.$notice")
    if (notice == PauseNotice.REFUSED) state.refusal?.let { Failure(it, "pause.refusal") }
}

@Composable
private fun PauseEffects() {
    Text(stringResource(R.string.moderation_pause_stops), Modifier.testTag("pause.effects"))
    Text(stringResource(R.string.moderation_pause_keeps))
}

@Composable
private fun PauseForm(state: PauseState, pause: PauseModel) {
    PauseEffects()
    Subheading(R.string.moderation_pause_reasons)
    (PauseReason.entries - PauseReason.UNKNOWN).forEach { reason ->
        CheckRow(stringResource(reason.label), reason in state.reasons, "pause.reason.$reason", !state.working) { pause.choose(reason, it) }
    }
    val message = state.message ?: stringResource(R.string.moderation_pause_message_default)
    OutlinedTextField(message, pause::edit, enabled = !state.working, minLines = 2, isError = message.trim().length > PUBLIC_MESSAGE_MAX,
        label = { Text(stringResource(R.string.moderation_pause_message)) },
        supportingText = { Text(stringResource(R.string.moderation_pause_message_help, message.trim().length, PUBLIC_MESSAGE_MAX)) },
        modifier = Modifier.fillMaxWidth().testTag("pause.message"))
    if (state.reasons.isEmpty()) Text(stringResource(R.string.moderation_pause_choose))
    Button(onClick = { pause.ask(PauseCommand.PAUSE, message) },
        enabled = !state.working && state.reasons.isNotEmpty() && message.trim().length in 1..PUBLIC_MESSAGE_MAX,
        modifier = Modifier.testTag("pause.ask")) { Text(stringResource(R.string.moderation_pause_ask)) }
}

// ---- Words

@get:StringRes
private val CaseStatus.label get() = when (this) {
    CaseStatus.QUEUED -> R.string.moderation_queued
    CaseStatus.RESOLVED -> R.string.moderation_resolved
    CaseStatus.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val Visibility.label get() = when (this) {
    Visibility.VISIBLE -> R.string.moderation_visible
    Visibility.DELISTED -> R.string.moderation_delisted
    Visibility.SUSPENDED -> R.string.moderation_suspended
    Visibility.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val Appeal.label get() = when (this) {
    Appeal.NONE -> R.string.moderation_appeal_none
    Appeal.PENDING -> R.string.moderation_appeal_pending
    Appeal.UNDER_REVIEW -> R.string.moderation_appeal_review
    Appeal.UPHELD -> R.string.moderation_appeal_upheld
    Appeal.REJECTED -> R.string.moderation_appeal_rejected
    Appeal.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val Priority.label get() = when (this) {
    Priority.URGENT -> R.string.moderation_urgent
    Priority.HIGH -> R.string.moderation_high
    Priority.NORMAL -> R.string.moderation_normal
    Priority.LOW -> R.string.moderation_low
    Priority.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val SubjectType.label get() = when (this) {
    SubjectType.AID_POST -> R.string.moderation_type_post
    SubjectType.RESOURCE -> R.string.moderation_type_resource
    SubjectType.CONVERSATION -> R.string.moderation_type_conversation
    SubjectType.OTHER -> R.string.moderation_type_other
    SubjectType.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val Origin.label get() = when (this) {
    Origin.VISITOR -> R.string.moderation_origin_visitor
    Origin.SOURCED -> R.string.moderation_origin_sourced
    Origin.SYNTHETIC -> R.string.moderation_origin_synthetic
    Origin.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val CaseAction.label get() = when (this) {
    CaseAction.REOPEN -> R.string.moderation_reopen
    CaseAction.SUSPEND -> R.string.moderation_suspend
    CaseAction.DELIST -> R.string.moderation_delist
    CaseAction.RESTORE -> R.string.moderation_restore
    CaseAction.OPEN_APPEAL -> R.string.moderation_open_appeal
    CaseAction.REVIEW_APPEAL -> R.string.moderation_review_appeal
    CaseAction.UPHOLD_APPEAL -> R.string.moderation_uphold_appeal
    CaseAction.REJECT_APPEAL -> R.string.moderation_reject_appeal
    CaseAction.UNKNOWN -> R.string.moderation_unknown
}

private val HIDDEN_BY_A_MARK = setOf("app.patchwork.aid.post", "app.patchwork.directory.resource", "app.patchwork.volunteer.profile")

private val Case.hiddenByAMark get() = uri.startsWith("at://") && uri.split('/').getOrNull(3) in HIDDEN_BY_A_MARK

/** What people will notice. On anything else than these three, such as an account or a conversation, a mark hides nothing. */
@StringRes
internal fun Case.effect(action: CaseAction): Int = when (action) {
    CaseAction.REOPEN -> R.string.moderation_reopen_effect
    CaseAction.SUSPEND -> if (hiddenByAMark) R.string.moderation_suspend_effect else R.string.moderation_mark_only_effect
    CaseAction.DELIST -> if (hiddenByAMark) R.string.moderation_delist_effect else R.string.moderation_mark_only_effect
    CaseAction.RESTORE -> R.string.moderation_restore_effect
    CaseAction.OPEN_APPEAL -> R.string.moderation_open_appeal_effect
    CaseAction.REVIEW_APPEAL -> R.string.moderation_review_appeal_effect
    CaseAction.UPHOLD_APPEAL -> R.string.moderation_uphold_appeal_effect
    CaseAction.REJECT_APPEAL -> R.string.moderation_reject_appeal_effect
    CaseAction.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val PauseReason.label get() = when (this) {
    PauseReason.PRIVACY -> R.string.moderation_reason_privacy
    PauseReason.AUTHORIZATION -> R.string.moderation_reason_authorization
    PauseReason.ABUSE -> R.string.moderation_reason_abuse
    PauseReason.INTEGRITY -> R.string.moderation_reason_integrity
    PauseReason.BACKLOG -> R.string.moderation_reason_backlog
    PauseReason.MONITORING -> R.string.moderation_reason_monitoring
    PauseReason.BACKUP -> R.string.moderation_reason_backup
    PauseReason.UNKNOWN -> R.string.moderation_unknown
}
