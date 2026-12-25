package org.example.patchwork.shell.scheduling

import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.displayLocale

/**
 * The time window part of a connection's screen. It reads again whenever [screenRead] changes, which is each
 * time the screen around it has read. Outside a member's screen it shows nothing.
 */
@Composable
fun SchedulingSection(connectionId: String, active: Boolean, screenRead: Any) {
    val member = LocalViewModelStoreOwner.current as? Member ?: return
    val model: SchedulingViewModel = viewModel { SchedulingViewModel(SchedulingApi(member.api, member.did)) }
    if (active) LaunchedEffect(model, connectionId, screenRead) { model.reload() }
    SchedulingPanel(connectionId, active, member.did, model.state, model, rememberTimePicker())
}

/** The phone's own date and time pickers. They close with the screen, so a sign-out leaves none open. */
@Composable
private fun rememberTimePicker(): (String, (String) -> Unit) -> Unit {
    val context = LocalContext.current
    val open = remember { arrayOfNulls<Dialog>(1) }
    DisposableEffect(open) { onDispose { open[0]?.dismiss() } }
    return { current, picked ->
        val start = if (current.isEmpty()) LocalDateTime.now() else LocalDateTime.parse(current)
        open[0] = DatePickerDialog(context, { _, year, month, day ->
            open[0] = TimePickerDialog(context, { _, hour, minute ->
                picked(LocalDateTime.of(year, month + 1, day, hour, minute).toString())
            }, start.hour, start.minute, DateFormat.is24HourFormat(context)).also { it.show() }
        }, start.year, start.monthValue - 1, start.dayOfMonth).also { it.show() }
    }
}

private val statusNames = mapOf(WindowStatus.PROPOSED to R.string.scheduling_status_proposed,
    WindowStatus.CONFIRMED to R.string.scheduling_status_confirmed,
    WindowStatus.DECLINED to R.string.scheduling_status_declined,
    WindowStatus.CANCELLED to R.string.scheduling_status_cancelled,
    WindowStatus.EXPIRED to R.string.scheduling_status_expired)

/**
 * [did] is the signed-in member's. A connection that is no longer [active] shows only why a change was not made,
 * or that it may not have been.
 */
@Composable
fun SchedulingPanel(connectionId: String, active: Boolean, did: String, state: SchedulingState,
    actions: SchedulingActions, pickTime: (current: String, picked: (String) -> Unit) -> Unit) {
    val notice = state.notice?.takeIf { it.connectionId == connectionId }
    if (!active) {
        notice?.takeIf { !it.done }?.let { Status(it.text, "scheduling.notice") }
        return
    }
    Column(Modifier.fillMaxWidth().testTag("scheduling.section"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(R.string.scheduling_heading)
        Text(stringResource(R.string.scheduling_description))
        notice?.let { Status(it.text, "scheduling.notice") }
        if (state.sending == connectionId) Status(R.string.scheduling_saving, "scheduling.saving")
        if (state.windows == null) {
            if (state.loading) Status(R.string.scheduling_loading, "scheduling.loading")
            state.loadFailure?.let {
                Status(it, "scheduling.error")
                OutlinedButton(onClick = actions::reload, modifier = Modifier.testTag("scheduling.retry")) {
                    Text(stringResource(R.string.scheduling_retry))
                }
            }
            return@Column
        }
        val window = state.window(connectionId)
        Current(connectionId, window, did, state, actions)
        if (window.mayPropose()) Form(connectionId, window, state, actions, pickTime)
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

@Composable
private fun Line(@StringRes text: Int, tag: String, vararg values: Any) {
    Text(stringResource(text, *values), Modifier.testTag(tag))
}

@Composable
private fun Current(connectionId: String, window: Window?, did: String, state: SchedulingState,
    actions: SchedulingActions) {
    Heading(R.string.scheduling_current)
    if (window == null) {
        Line(R.string.scheduling_none, "scheduling.none")
        return
    }
    val idle = state.sending == null
    // The answer being asked about, and the version of the window it was asked about.
    var confirming by remember { mutableStateOf<Pair<Decision, Int>?>(null) }
    fun decide(decision: Decision) = actions.decide(connectionId, decision, window.version)
    Line(statusNames[window.status] ?: R.string.status_unknown, "scheduling.status")
    if (window.status == WindowStatus.PROPOSED) Line(
        if (window.proposer == did) R.string.scheduling_proposed_by_you else R.string.scheduling_proposed_by_them,
        "scheduling.proposer")
    Times(window, state.zone)
    when (window.status) {
        WindowStatus.DECLINED, WindowStatus.CANCELLED ->
            if (!window.canPropose) Line(R.string.scheduling_their_turn, "scheduling.theirTurn")
        WindowStatus.UNKNOWN -> Line(R.string.scheduling_unknown, "scheduling.unknown")
        else -> {}
    }
    if (window.allows(Decision.ACCEPT, did)) {
        Button(onClick = { decide(Decision.ACCEPT) }, enabled = idle, modifier = Modifier.testTag("scheduling.accept")) {
            Text(stringResource(R.string.scheduling_accept))
        }
        OutlinedButton(onClick = { confirming = Decision.DECLINE to window.version }, enabled = idle,
            modifier = Modifier.testTag("scheduling.decline")) { Text(stringResource(R.string.scheduling_decline)) }
    }
    if (window.allows(Decision.CANCEL, did)) OutlinedButton(
        onClick = { confirming = Decision.CANCEL to window.version }, enabled = idle,
        modifier = Modifier.testTag("scheduling.cancel")) { Text(stringResource(R.string.scheduling_cancel)) }
    val decision = confirming?.takeIf { it.second == window.version && window.allows(it.first, did) }?.first ?: return
    val decline = decision == Decision.DECLINE
    AlertDialog(onDismissRequest = { confirming = null },
        title = { Text(stringResource(if (decline) R.string.scheduling_decline_question
            else R.string.scheduling_cancel_question)) },
        text = { Text(stringResource(if (decline) R.string.scheduling_decline_explained
            else R.string.scheduling_cancel_explained)) },
        confirmButton = {
            TextButton(onClick = { confirming = null; decide(decision) },
                modifier = Modifier.testTag("scheduling.confirm")) {
                Text(stringResource(if (decline) R.string.scheduling_decline else R.string.scheduling_cancel))
            }
        },
        dismissButton = {
            TextButton(onClick = { confirming = null }, modifier = Modifier.testTag("scheduling.keep")) {
                Text(stringResource(R.string.inbox_go_back))
            }
        })
}

/** The window in the phone's zone and, when that is another one, in the zone it was proposed in. */
@Composable
private fun Times(window: Window, phone: ZoneId) {
    val locale = displayLocale()
    Line(R.string.scheduling_in_phone_zone, "scheduling.zone", phone.id)
    Line(R.string.scheduling_starts_at, "scheduling.startsAt", zonedText(window.start, phone, locale))
    Line(R.string.scheduling_ends_at, "scheduling.endsAt", zonedText(window.end, phone, locale))
    if (window.timezone == phone.id) return
    val there = zoneNamed(window.timezone)
    if (there == null) {
        Line(R.string.scheduling_zone_unknown, "scheduling.proposedZone", window.timezone)
        return
    }
    Line(R.string.scheduling_in_their_zone, "scheduling.proposedZone", window.timezone)
    Line(R.string.scheduling_starts_at, "scheduling.proposedStartsAt", zonedText(window.start, there, locale))
    Line(R.string.scheduling_ends_at, "scheduling.proposedEndsAt", zonedText(window.end, there, locale))
}

@Composable
private fun Form(connectionId: String, window: Window?, state: SchedulingState, actions: SchedulingActions,
    pickTime: (String, (String) -> Unit) -> Unit) {
    val idle = state.sending == null
    val draft = state.drafts[connectionId] ?: Draft()
    val zone = draft.zone ?: state.zone
    Heading(R.string.scheduling_propose_heading)
    Line(R.string.scheduling_entry_zone, "scheduling.entryZone", zone.id)
    if (zone != state.zone) Line(R.string.scheduling_zone_changed, "scheduling.zoneChanged", state.zone.id)
    TimeField(R.string.scheduling_start, draft.start, zone, "scheduling.start", idle, pickTime) {
        actions.edit(connectionId, draft.copy(start = it))
    }
    TimeField(R.string.scheduling_end, draft.end, zone, "scheduling.end", idle, pickTime) {
        actions.edit(connectionId, draft.copy(end = it))
    }
    if (draft.zone != null) TextButton(onClick = { actions.edit(connectionId, Draft()) }, enabled = idle,
        modifier = Modifier.testTag("scheduling.clear")) { Text(stringResource(R.string.scheduling_clear)) }
    Button(onClick = { actions.propose(connectionId) }, enabled = idle, modifier = Modifier.testTag("scheduling.propose")) {
        Text(stringResource(if (window?.status == WindowStatus.PROPOSED) R.string.scheduling_counter
            else R.string.scheduling_propose))
    }
}

/** One end of the window being written, with what a clock change does to the time picked. */
@Composable
private fun TimeField(@StringRes label: Int, time: PickedTime, zone: ZoneId, tag: String, enabled: Boolean,
    pickTime: (String, (String) -> Unit) -> Unit, change: (PickedTime) -> Unit) {
    val locale = displayLocale()
    val offsets = time.offsets(zone)
    val written = if (time.local.isEmpty()) stringResource(R.string.scheduling_time_unset)
        else DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
            .format(LocalDateTime.parse(time.local)) +
            (offsets.singleOrNull()?.let { " (${offsetText(it)})" } ?: "")
    val spoken = "${stringResource(label)}: $written"
    Text(stringResource(label))
    OutlinedButton(onClick = { pickTime(time.local) { change(PickedTime(it)) } }, enabled = enabled,
        modifier = Modifier.testTag(tag).semantics { contentDescription = spoken }) { Text(written) }
    if (time.local.isEmpty()) return
    if (offsets.isEmpty()) Text(stringResource(R.string.scheduling_skipped),
        Modifier.testTag("$tag.skipped"), color = MaterialTheme.colorScheme.error)
    if (offsets.size < 2) return
    Text(stringResource(R.string.scheduling_repeated), Modifier.testTag("$tag.repeated"))
    offsets.forEachIndexed { index, offset ->
        val later = index == 1
        Row(Modifier.fillMaxWidth().testTag(if (later) "$tag.later" else "$tag.earlier")
            .selectable(time.later == later, enabled = enabled, role = Role.RadioButton) { change(time.copy(later = later)) }
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = time.later == later, onClick = null, enabled = enabled)
            Text(stringResource(if (later) R.string.scheduling_second else R.string.scheduling_first, offsetText(offset)),
                Modifier.padding(start = 8.dp))
        }
    }
}
