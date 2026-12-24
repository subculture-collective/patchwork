package org.example.patchwork.shell.corrections

import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthViewModel
import org.example.patchwork.shell.listing.shareUrl
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.organizations.sensitiveClip
import org.example.patchwork.shell.signup.PasteOnly
import org.example.patchwork.shell.signup.PrivateInput
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.SecureWindow

/** A member's reports and drafts go when they sign out. Signed out, they stay while the app runs. */
@Composable
private fun correctionsModel(member: Member?): CorrectionsViewModel {
    val owner = member ?: checkNotNull(LocalViewModelStoreOwner.current)
    return viewModel(owner) { CorrectionsViewModel(CorrectionsApi(BuildConfig.API_BASE_URL, member?.api)) }
}

/** The report form on a listing. */
@Composable
fun ListingReport(uri: String) {
    val auth: AuthViewModel = viewModel()
    val member = auth.member
    val model = correctionsModel(member)
    // Until the saved session has been checked, nobody can say whether this report is a member's.
    ReportPanel(uri, model.state, model, ready = member != null || !auth.busy)
}

/** Where someone without an account, or not signed in, checks a report. */
@Composable
fun ReceiptCheckEntry(member: Member?) {
    val model = correctionsModel(member)
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth().testTag("corrections.visitor")) {
        Text(stringResource(R.string.corrections_check_title))
    }
    if (open) ReceiptCheckPanel("", model.state, model)
}

val correctionsScreen = MemberScreen("corrections", R.string.corrections_mine) { member ->
    val model = correctionsModel(member)
    // A reviewer may have decided something since the screen was last open.
    LaunchedEffect(Unit) { model.load(model.state.mine.page) }
    MyReportsPanel(model.state, model)
}

@Composable
fun ReportPanel(uri: String, state: CorrectionsState, actions: CorrectionsActions, ready: Boolean = true) {
    var open by rememberSaveable(uri) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth().testTag("corrections.report.open")) {
        Text(stringResource(R.string.corrections_report))
    }
    if (!open) return
    val report = state.report(uri)
    Text(stringResource(R.string.corrections_privacy))
    if (report.sent) {
        Notice(report.message ?: R.string.corrections_submitted, "corrections.sent")
    } else {
        Text(stringResource(R.string.corrections_category))
        ChoiceMenu(report.category, correctionCategories, { categoryName(it) }, !report.busy, "corrections.category") {
            actions.editReport(uri, it, report.text)
        }
        TextFields(report.text, R.string.corrections_explanation, "corrections", !report.busy) {
            actions.editReport(uri, report.category, it)
        }
        report.message?.let { Notice(it, "corrections.message") }
        if (report.unanswered) Notice(R.string.corrections_unanswered, "corrections.unanswered")
        Button(onClick = { actions.submit(uri) }, enabled = ready && !report.busy && report.text.complete,
            modifier = Modifier.testTag("corrections.submit")) {
            Text(stringResource(if (report.busy) R.string.corrections_sending else R.string.corrections_submit))
        }
    }
    report.receipt?.takeIf { !report.busy }?.let { receipt ->
        Receipt(receipt)
        if (report.sent) OutlinedButton(onClick = { actions.forget(uri) }, modifier = Modifier.testTag("corrections.forget")) {
            Text(stringResource(R.string.corrections_forget))
        }
    }
    ReceiptCheckPanel(uri, state, actions)
}

/** Shown as text that cannot be selected, so the only way to copy it marks it as sensitive. */
@Composable
private fun Receipt(receipt: String) {
    val context = LocalContext.current
    val label = stringResource(R.string.corrections_receipt)
    SecureWindow()
    Text(stringResource(R.string.corrections_receipt_help))
    Text(receipt, Modifier.testTag("corrections.code"), style = MaterialTheme.typography.bodyLarge)
    OutlinedButton(onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(sensitiveClip(label, receipt))
    }, modifier = Modifier.testTag("corrections.copy")) { Text(stringResource(R.string.corrections_copy)) }
    Text(stringResource(R.string.corrections_receipt_not_saved))
}

/** [place] is the listing this is shown on, or "" away from one. */
@Composable
fun ReceiptCheckPanel(place: String, state: CorrectionsState, actions: CorrectionsActions) {
    val lookup = state.lookup(place)
    val valid = isReceipt(lookup.receipt)
    if (lookup.receipt.isNotEmpty()) SecureWindow()
    // The receipt works like a password: nothing typed here is learned, suggested or copied out.
    val clipboard = LocalClipboardManager.current
    CompositionLocalProvider(LocalClipboardManager provides remember(clipboard) { PasteOnly(clipboard) }) {
        PrivateInput {
            OutlinedTextField(lookup.receipt, { actions.editReceipt(place, it) }, enabled = !lookup.busy, singleLine = true,
                isError = lookup.receipt.isNotEmpty() && !valid,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                label = { Text(stringResource(R.string.corrections_receipt)) },
                supportingText = if (lookup.receipt.isEmpty() || valid) null
                    else ({ Text(stringResource(R.string.corrections_receipt_invalid)) }),
                modifier = Modifier.fillMaxWidth().testTag("corrections.receipt"))
        }
    }
    Button(onClick = { actions.check(place) }, enabled = !lookup.busy && valid,
        modifier = Modifier.testTag("corrections.check")) {
        Text(stringResource(if (lookup.busy) R.string.corrections_checking else R.string.corrections_check))
    }
    if (lookup.receipt.isNotEmpty()) TextButton(onClick = { actions.editReceipt(place, "") }, enabled = !lookup.busy,
        modifier = Modifier.testTag("corrections.clear")) { Text(stringResource(R.string.corrections_clear)) }
    lookup.message?.let { Notice(it, "corrections.lookup.message") }
    lookup.correction?.let { CorrectionCard(it, state.followUp(it.id), place, actions) }
}

@Composable
fun MyReportsPanel(state: CorrectionsState, actions: CorrectionsActions) {
    val mine = state.mine
    OutlinedButton(onClick = { actions.load(mine.page) }, enabled = !mine.busy,
        modifier = Modifier.testTag("corrections.mine.refresh")) { Text(stringResource(R.string.corrections_refresh)) }
    if (mine.busy) Text(stringResource(R.string.corrections_loading), Modifier.testTag("corrections.mine.loading"))
    mine.failure?.let {
        Notice(it, "corrections.mine.error")
        Button(onClick = { actions.load(mine.page) }, enabled = !mine.busy,
            modifier = Modifier.testTag("corrections.mine.retry")) { Text(stringResource(R.string.corrections_retry)) }
    }
    if (!mine.busy && mine.items?.isEmpty() == true) {
        Text(stringResource(R.string.corrections_empty), Modifier.testTag("corrections.mine.empty"))
    }
    mine.items?.forEach { CorrectionCard(it, state.followUp(it.id), null, actions) }
    if (mine.page > 1) OutlinedButton(onClick = { actions.load(mine.page - 1) }, enabled = !mine.busy,
        modifier = Modifier.testTag("corrections.mine.previous")) { Text(stringResource(R.string.corrections_previous)) }
    if (mine.hasNext) OutlinedButton(onClick = { actions.load(mine.page + 1) }, enabled = !mine.busy,
        modifier = Modifier.testTag("corrections.mine.next")) { Text(stringResource(R.string.corrections_next)) }
    HorizontalDivider()
    Text(stringResource(R.string.corrections_check_title), style = MaterialTheme.typography.titleMedium)
    ReceiptCheckPanel("", state, actions)
}

/** One report as the web shows it, with the answer form while the reviewer is waiting. */
@Composable
private fun CorrectionCard(correction: Correction, followUp: FollowUp, place: String?, actions: CorrectionsActions) {
    val links = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().testTag("corrections.card"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text(stringResource(statusName(correction.status)), Modifier.testTag("corrections.status"),
            style = MaterialTheme.typography.titleMedium)
        correction.changes.forEach { (field, value) ->
            Text(stringResource(R.string.corrections_field_line, stringResource(fieldName(field)),
                value.ifEmpty { stringResource(R.string.corrections_removed) }))
        }
        if (correction.explanation.isNotEmpty()) Text(correction.explanation)
        if (correction.response.isNotEmpty()) Text(correction.response)
        TextButton(onClick = { runCatching { links.openUri(shareUrl(BuildConfig.WEB_ORIGIN, correction.resourceUri)) } }) {
            Text(stringResource(R.string.corrections_view_listing))
        }
        if (correction.status == "needs-information") {
            TextFields(followUp.text, R.string.corrections_followup, "corrections.followup", !followUp.busy) {
                actions.editFollowUp(correction.id, it)
            }
            Button(onClick = { actions.respond(correction, place) }, enabled = !followUp.busy && followUp.text.complete,
                modifier = Modifier.testTag("corrections.followup.send")) {
                Text(stringResource(if (followUp.busy) R.string.corrections_sending else R.string.corrections_followup_send))
            }
        }
        followUp.message?.let { Notice(it, "corrections.followup.message") }
    }
}

@Composable
private fun TextFields(text: CorrectionText, @StringRes label: Int, tag: String, enabled: Boolean,
    onChange: (CorrectionText) -> Unit) {
    OutlinedTextField(text.explanation, { onChange(text.copy(explanation = it)) }, enabled = enabled, minLines = 3,
        isError = text.explanation.isNotEmpty() && !text.explanationValid,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        label = { Text(stringResource(label)) },
        supportingText = { Text(stringResource(R.string.corrections_explanation_limit, MIN_EXPLANATION, MAX_EXPLANATION)) },
        modifier = Modifier.fillMaxWidth().testTag("$tag.explanation"))
    OutlinedTextField(text.source, { onChange(text.copy(source = it)) }, enabled = enabled, singleLine = true,
        isError = !text.sourceValid,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        label = { Text(stringResource(R.string.corrections_source)) },
        supportingText = if (text.sourceValid) null else ({ Text(stringResource(R.string.corrections_source_invalid)) }),
        modifier = Modifier.fillMaxWidth().testTag("$tag.source"))
}

/** A message that a screen reader announces when it appears. */
@Composable
private fun Notice(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun categoryName(category: String): String = stringResource(when (category) {
    "contact" -> R.string.corrections_category_contact
    "hours" -> R.string.corrections_category_hours
    "access" -> R.string.corrections_category_access
    "closure" -> R.string.corrections_category_closure
    else -> R.string.corrections_category_other
})

@StringRes
private fun statusName(status: String): Int = when (status) {
    "pending" -> R.string.corrections_status_pending
    "needs-information" -> R.string.corrections_status_needs_information
    "applied" -> R.string.corrections_status_applied
    "denied" -> R.string.corrections_status_denied
    "duplicate" -> R.string.corrections_status_duplicate
    else -> R.string.corrections_status_unknown
}

@StringRes
private fun fieldName(field: String): Int = when (field) {
    "name" -> R.string.corrections_field_name
    "openHours" -> R.string.corrections_field_hours
    "eligibilityNotes" -> R.string.corrections_field_access
    "url" -> R.string.corrections_field_url
    else -> R.string.corrections_field_phone
}
