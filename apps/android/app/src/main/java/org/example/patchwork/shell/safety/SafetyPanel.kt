package org.example.patchwork.shell.safety

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.ui.ChoiceMenu

/** Reporting and blocking for the signed-in member, or null when nobody is signed in. */
val LocalSafety = compositionLocalOf<SafetyActions?> { null }

/** What is closed right now for everyone, or for this account until it accepts the current policies. */
class Restrictions(val service: ServiceState = ServiceState(), val consent: Boolean = false, val check: () -> Unit = {}) {
    val paused get() = service.service == Service.PAUSED
}
val LocalRestrictions = compositionLocalOf { Restrictions() }

@Composable
fun safety(member: Member): SafetyViewModel = viewModel(viewModelStoreOwner = member.kept) {
    SafetyViewModel(SafetyApi(member.api), member.did, member.session::startOver)
}

val safetyScreen = MemberScreen("safety", R.string.safety_title) { SafetyPanel(LocalRestrictions.current) }

/** The ways to report the post or profile at [uri] and to block who published it. Never on the member's own. */
@Composable
fun RecordSafety(uri: String, profile: Boolean = false) {
    val author = author(uri) ?: return
    val actions = LocalSafety.current
    if (actions == null) {
        Text(stringResource(if (profile) R.string.safety_sign_in_profile else R.string.safety_sign_in_post),
            Modifier.testTag("safety.signIn"))
        return
    }
    if (author == actions.did) return
    ReportButton(uri, profile)
    BlockButton(author)
}

@Composable
fun ReportButton(uri: String, profile: Boolean = false) {
    val actions = LocalSafety.current?.takeIf { author(uri) != null } ?: return
    OutlinedButton(onClick = { actions.startReport(uri) }, modifier = Modifier.testTag("safety.report")) {
        Text(stringResource(if (profile) R.string.safety_report_profile else R.string.safety_report_post))
    }
}

/** [name] is how the screen calls this person, if it does. */
@Composable
fun BlockButton(did: String, name: String? = null) {
    val actions = LocalSafety.current?.takeIf { it.did != did } ?: return
    if (did in actions.state.blocked) Text(stringResource(R.string.safety_is_blocked), Modifier.testTag("safety.isBlocked"))
    else OutlinedButton(onClick = { actions.startBlock(did, name) }, modifier = Modifier.testTag("safety.block")) {
        Text(if (name == null) stringResource(R.string.safety_block) else stringResource(R.string.safety_block_name, name))
    }
}

/** Put once above the tabs, so a question stays while the screen that asked it is cleared. */
@Composable
fun SafetyHost() {
    val actions = LocalSafety.current ?: return
    actions.state.report?.let { ReportDialog(it, actions) }
    actions.state.block?.let { BlockDialog(it, actions) }
}

@Composable
private fun ReportDialog(report: Report, actions: SafetyActions) {
    val progress = report.progress
    val open = progress.run { !busy && !unconfirmed && !done }
    Question(R.string.safety_report_title, progress, actions, "safety.report", R.string.safety_report_send,
        R.string.safety_report_sending, report.reason != null, actions::report) {
        if (!progress.done) ReportForm(report, open, actions)
    }
}

@Composable
internal fun ReportForm(report: Report, open: Boolean, actions: SafetyActions) {
    Text(stringResource(R.string.safety_report_explained))
    Text(stringResource(R.string.outcomes_not_emergency), Modifier.testTag("safety.emergency"))
    Text(stringResource(R.string.safety_reason), style = MaterialTheme.typography.titleSmall)
    ChoiceMenu(report.reason, ReportReason.entries, { stringResource(it?.label ?: R.string.safety_reason_choose) },
        open, "safety.reason") { actions.edit(it, report.details) }
    // No rememberSaveable: what is written here is private.
    OutlinedTextField(report.details, { actions.edit(report.reason, it) }, enabled = open, minLines = 3,
        label = { Text(stringResource(R.string.safety_details)) },
        supportingText = { Text(stringResource(R.string.safety_details_help, report.details.length, DETAILS_MAX)) },
        modifier = Modifier.fillMaxWidth().testTag("safety.details"))
}

private val blockEffects = listOf(R.string.safety_block_hides, R.string.safety_block_arrangements,
    R.string.safety_block_contact, R.string.safety_block_groups, R.string.safety_block_private,
    R.string.safety_block_lasting, R.string.safety_block_clears)

@Composable
private fun BlockDialog(block: Block, actions: SafetyActions) {
    Question(R.string.safety_block_question, block.progress, actions, "safety.block", R.string.safety_block_confirm,
        R.string.safety_blocking, true, actions::block) {
        block.name?.let { Text(it, Modifier.testTag("safety.block.name"), style = MaterialTheme.typography.titleSmall) }
        if (!block.progress.done) BlockEffects()
    }
}

@Composable
internal fun BlockEffects() = blockEffects.forEach { Text(stringResource(it)) }

/** One question, its answer and what became of it, in a window that is left out of screenshots. */
@Composable
private fun Question(@StringRes title: Int, progress: Progress, actions: SafetyActions, tag: String, @StringRes yes: Int,
    @StringRes working: Int, ready: Boolean, act: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(onDismissRequest = actions::close,
        properties = DialogProperties(dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // First, so that it is not below the fold when it appears.
                (if (progress.busy) working else progress.message)?.let {
                    Text(stringResource(it), Modifier.testTag("$tag.message").semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.titleSmall)
                }
                content()
            }
        },
        confirmButton = {
            if (!progress.done) TextButton(onClick = act, enabled = ready && !progress.busy,
                modifier = Modifier.testTag("$tag.confirm")) {
                Text(stringResource(if (progress.unconfirmed) R.string.safety_retry else yes))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::close, enabled = !progress.busy, modifier = Modifier.testTag("$tag.close")) {
                Text(stringResource(if (progress.done || progress.unconfirmed) R.string.safety_close else R.string.safety_cancel))
            }
        })
}

/** Above every screen: what is closed right now, and what still works. */
@Composable
fun RestrictionNotices(restrictions: Restrictions, openAccount: (() -> Unit)?) {
    val service = restrictions.service
    if (service.service == Service.PAUSED || service.service == Service.UNCLEAR) Notice("restriction.service") {
        ServiceText(service)
        CheckAgain(restrictions, "restriction.check")
    }
    if (restrictions.consent && openAccount != null) Notice("restriction.consent") {
        Text(stringResource(R.string.safety_consent), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.safety_consent_help))
        Button(onClick = openAccount, modifier = Modifier.testTag("restriction.consent.open")) {
            Text(stringResource(R.string.safety_consent_open))
        }
    }
}

@Composable
private fun Notice(tag: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().testTag(tag).semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun ServiceText(state: ServiceState) {
    Text(stringResource(when (state.service) {
        Service.UNCHECKED -> R.string.safety_service_unchecked
        Service.RUNNING -> R.string.safety_service_running
        Service.PAUSED -> R.string.safety_service_paused
        Service.UNCLEAR -> R.string.safety_service_unclear
        Service.UNREACHABLE -> R.string.safety_service_unreachable
    }), Modifier.testTag("service.state"), style = MaterialTheme.typography.titleMedium)
    if (state.service == Service.PAUSED) {
        // Moderators write this one, so it is shown as it came.
        if (state.message.isNotEmpty()) Text(state.message, Modifier.testTag("service.message"))
        Text(stringResource(R.string.safety_service_paused_help))
    }
}

@Composable
private fun CheckAgain(restrictions: Restrictions, tag: String) {
    OutlinedButton(onClick = restrictions.check, enabled = !restrictions.service.checking, modifier = Modifier.testTag(tag)) {
        Text(stringResource(R.string.safety_service_check))
    }
}

/** Where reporting and blocking are, what the app cannot do yet, and whether Patchwork is paused. */
@Composable
fun SafetyPanel(restrictions: Restrictions) {
    Text(stringResource(R.string.outcomes_not_emergency))
    Heading(R.string.safety_how_report)
    Text(stringResource(R.string.safety_how_report_help))
    Heading(R.string.safety_how_block)
    Text(stringResource(R.string.safety_how_block_help))
    Heading(R.string.safety_list)
    Text(stringResource(R.string.safety_list_unavailable), Modifier.testTag("safety.list.unavailable"))
    Heading(R.string.safety_service)
    if (restrictions.paused || restrictions.service.service == Service.UNCLEAR)
        Text(stringResource(R.string.safety_service_above))
    else {
        ServiceText(restrictions.service)
        CheckAgain(restrictions, "service.check")
    }
}

@Composable
private fun Heading(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
