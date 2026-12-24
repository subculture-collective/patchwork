package org.example.patchwork.shell.privacy

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.ui.CheckRow

private const val EXPORT_NAME = "patchwork-account-export.json"

val accountPrivacyScreen = MemberScreen("accountPrivacy", R.string.privacy_title) { member ->
    val resolver = LocalContext.current.applicationContext.contentResolver
    val model: AccountPrivacyModel = viewModel { AccountPrivacyModel(member.api, member.did, member.session) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        model.picked(uri?.let { PickedDocument(resolver, it) })
    }
    AccountPrivacyPanel(model.state, member.did, model, onExport = {
        model.picking()
        try { picker.launch(EXPORT_NAME) } catch (_: ActivityNotFoundException) { model.noPicker() }
    })
}

@Composable
fun AccountPrivacyPanel(state: AccountPrivacyState, did: String, actions: AccountPrivacyActions, onExport: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading(R.string.privacy_export)
        Text(stringResource(R.string.privacy_export_help))
        Text(stringResource(R.string.privacy_export_file))
        state.export?.let { ExportMessage(it) }
        Button(onClick = onExport, enabled = state.work == null, modifier = Modifier.testTag("privacy.export")) {
            Text(stringResource(if (state.work == PrivacyWork.EXPORTING) R.string.privacy_export_busy else R.string.privacy_export_start))
        }
        HorizontalDivider()
        Consequences()
        val choice = state.choice
        if (choice == null) {
            OutlinedButton(onClick = { actions.choose(CloseAccount.DEACTIVATE) }, enabled = state.work == null,
                modifier = Modifier.testTag("privacy.deactivate")) { Text(stringResource(R.string.privacy_deactivate)) }
            OutlinedButton(onClick = { actions.choose(CloseAccount.DELETE) }, enabled = state.work == null,
                modifier = Modifier.testTag("privacy.delete")) { Text(stringResource(R.string.privacy_delete)) }
        } else CloseForm(state, choice, did, actions)
    }
}

@Composable
private fun Heading(@StringRes text: Int) =
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)

@Composable
private fun Message(@StringRes text: Int, tag: String, error: Boolean = true) =
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)

@Composable
private fun ExportMessage(result: ExportResult) {
    when (val code = result.failure) {
        null -> Message(R.string.privacy_export_saved, "privacy.export.saved", error = false)
        EXPORT_INTERRUPTED -> Message(R.string.privacy_export_interrupted, "privacy.export.failure")
        EXPORT_NOT_WRITTEN -> Message(R.string.privacy_export_not_written, "privacy.export.failure")
        "INVALID_RESPONSE" -> Message(R.string.privacy_export_incomplete, "privacy.export.failure")
        else -> Message(memberFailureText(code), "privacy.export.failure")
    }
    if (result.leftover) Message(R.string.privacy_export_leftover, "privacy.export.leftover")
}

/** The same for both choices, because the server does the same for both. */
@Composable
private fun Consequences() {
    Heading(R.string.privacy_close)
    Text(stringResource(R.string.privacy_close_same))
    listOf(R.string.privacy_removed, R.string.privacy_owned, R.string.privacy_gifts).forEach { Text(stringResource(it)) }
    Text(stringResource(R.string.privacy_kept), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    listOf(R.string.privacy_kept_safety, R.string.privacy_kept_cases, R.string.privacy_kept_audit,
        R.string.privacy_kept_marker, R.string.privacy_kept_payments, R.string.privacy_kept_files)
        .forEach { Text(stringResource(it)) }
    Text(stringResource(R.string.privacy_provider), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.privacy_provider_help), Modifier.testTag("privacy.provider"))
}

@Composable
private fun CloseForm(state: AccountPrivacyState, choice: CloseAccount, did: String, actions: AccountPrivacyActions) {
    val idle = state.work == null
    val deleting = choice == CloseAccount.DELETE
    val unknown = state.step == CloseStep.UNKNOWN
    Text(stringResource(if (deleting) R.string.privacy_delete_confirm else R.string.privacy_deactivate_confirm),
        Modifier.testTag("privacy.question").semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.privacy_account, did), Modifier.testTag("privacy.account"))
    Text(stringResource(if (deleting) R.string.privacy_delete_help else R.string.privacy_deactivate_help))
    if (deleting) CheckRow(stringResource(R.string.privacy_delete_understood), state.understood, "privacy.understood",
        idle, actions::understand)
    when (state.step) {
        CloseStep.ASKING -> {}
        CloseStep.STILL_OPEN -> Message(R.string.privacy_still_open, "privacy.stillOpen", error = false)
        CloseStep.UNKNOWN -> {
            Message(R.string.privacy_no_answer, "privacy.noAnswer")
            Button(onClick = actions::check, enabled = idle, modifier = Modifier.testTag("privacy.check")) {
                Text(stringResource(if (state.work == PrivacyWork.CHECKING) R.string.privacy_checking else R.string.privacy_check))
            }
        }
        CloseStep.REFUSED -> if (state.refusal == STEP_UP) {
            Message(R.string.privacy_step_up, "privacy.stepUp")
            Button(onClick = actions::signInAgain, enabled = idle, modifier = Modifier.testTag("privacy.signInAgain")) {
                Text(stringResource(R.string.privacy_step_up_start))
            }
        } else {
            Message(R.string.privacy_refused, "privacy.refused")
            Message(memberFailureText(state.refusal.orEmpty()), "privacy.reason")
        }
    }
    Button(onClick = actions::confirm, enabled = idle && (!deleting || state.understood),
        colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError),
        modifier = Modifier.testTag("privacy.confirm")) {
        Text(stringResource(when {
            state.work == PrivacyWork.CLOSING -> if (deleting) R.string.privacy_deleting else R.string.privacy_deactivating
            unknown -> R.string.privacy_send_again
            deleting -> R.string.privacy_delete_submit
            else -> R.string.privacy_deactivate_submit
        }))
    }
    // "Keep my account" would promise something that is not known without an answer.
    if (!unknown) TextButton(onClick = { actions.choose(null) }, enabled = idle, modifier = Modifier.testTag("privacy.keep")) {
        Text(stringResource(R.string.privacy_keep))
    }
}
