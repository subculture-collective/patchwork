package org.example.patchwork.shell.verification

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.attachments.*
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.stewardship.StewardshipApi
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayDate

val verificationScreen = MemberScreen("verification", R.string.verification_title) { VerificationScreen(it) }

private val evidenceText = FilesText(R.string.verification_files, R.string.verification_files_help, R.string.verification_files_removal,
    R.string.verification_files_empty, R.string.verification_files_delete)

@Composable
fun VerificationScreen(member: Member) {
    // Evidence, notes and an exact address: no screenshots, and nothing in the recent-apps preview.
    SecureWindow()
    val context = LocalContext.current
    val app = context.applicationContext
    val model: VerificationViewModel = viewModel {
        VerificationViewModel(member.did, VerificationApi(member.api), OrganizationsApi(member.api), StewardshipApi(member.api))
    }
    val files: AttachmentsViewModel = viewModel(key = "attachments verification") {
        AttachmentsViewModel(AttachmentsApi(member.api), null, { openFile(app, it) }, purpose = VERIFICATION_EVIDENCE, limit = null,
            photos = PhotoInbox.of(app))
    }
    // Decisions, roles and dates can have changed since the screen was last open.
    LaunchedEffect(model) { model.reload() }
    DisposableEffect(model) {
        // Turning the phone keeps a typed address. Leaving the screen does not.
        onDispose { if (context.activity()?.isChangingConfigurations != true) model.forgetAddress() }
    }
    val pickers = rememberPickers(files)
    val list = files.state.list
    val ready = list.orEmpty().filter { it.status == FileStatus.READY }
    LaunchedEffect(list, model.state.busy) { if (list != null) model.filesChanged(ready.map { it.id }.toSet()) }
    VerificationPanel(model.state, member.did, ready, files.state.shown != null, model) {
        AttachmentsPanel(files.state, files, true, pickers.image, pickers.pdf, pickers.camera, evidenceText)
    }
}

/** [files] are the evidence files that can go with an application, and [evidence] shows and adds them. */
@Composable
fun VerificationPanel(state: VerificationState, did: String, files: List<Attachment>, fileOpen: Boolean, actions: VerificationActions,
    evidence: @Composable () -> Unit) {
    if (fileOpen) return evidence()
    Text(stringResource(R.string.verification_description))
    state.notice?.let { Announced(it, "verification.notice") }
    if (state.busy) Announced(R.string.verification_loading, "verification.loading")
    state.loadFailure?.let {
        Announced(it, "verification.error")
        Button(onClick = actions::reload, enabled = !state.busy, modifier = Modifier.testTag("verification.retry")) {
            Text(stringResource(R.string.verification_retry))
        }
    }
    val record = state.record ?: return
    Applications(state, record, actions)
    ApplicationForm(state, did, files, actions, evidence)
    AddressForm(state, did, actions)
    record.addresses.forEach { AddressCard(state, it) }
}

@Composable
private fun Announced(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Field(value: String, @StringRes label: Int, enabled: Boolean, tag: String, help: String? = null, lines: Int = 1,
    error: Boolean = false, keyboard: KeyboardOptions = KeyboardOptions.Default, change: (String) -> Unit) {
    OutlinedTextField(value, change, Modifier.fillMaxWidth().testTag(tag), enabled = enabled, label = { Text(stringResource(label)) },
        supportingText = help?.let { { Text(it) } }, isError = error, singleLine = lines == 1, minLines = lines, keyboardOptions = keyboard)
}

@Composable
internal fun statusName(status: String) = stringResource(when (status) {
    "pending" -> R.string.verification_status_pending
    "under-review" -> R.string.verification_status_under_review
    "approved" -> R.string.verification_status_approved
    "denied" -> R.string.verification_status_denied
    "revoked" -> R.string.verification_status_revoked
    "expired" -> R.string.verification_status_expired
    "upheld" -> R.string.verification_status_upheld
    "rejected" -> R.string.verification_status_rejected
    "quarantined" -> R.string.verification_status_quarantined
    else -> R.string.verification_status_unknown
})

@Composable
internal fun subjectName(subject: Subject?) = stringResource(when (subject) {
    Subject.VOLUNTEER -> R.string.verification_volunteer
    Subject.ORGANIZATION -> R.string.verification_organization
    Subject.RESOURCE -> R.string.verification_resource
    null -> R.string.verification_subject_unknown
})

/** The name of an organization or listing the member can still see, or else its address. */
private fun VerificationState.name(organizationId: String, resourceUri: String?) =
    if (resourceUri == null) organizations.find { it.id == organizationId }?.profile?.name ?: organizationId
    else resources[organizationId]?.find { it.uri == resourceUri }?.name ?: resourceUri

@Composable
private fun Applications(state: VerificationState, record: VerificationRecord, actions: VerificationActions) {
    val idle = !state.busy
    Heading(R.string.verification_status)
    if (record.applications.isEmpty()) Text(stringResource(R.string.verification_none), Modifier.testTag("verification.none"))
    record.applications.forEach { item ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("verification.application.${item.id}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(when (item.subject) {
                    Subject.ORGANIZATION -> stringResource(R.string.verification_line, subjectName(item.subject), state.name(item.organizationId, null))
                    Subject.RESOURCE -> stringResource(R.string.verification_line, subjectName(item.subject),
                        state.name(item.organizationId, item.subjectRef))
                    else -> subjectName(item.subject)
                }, style = MaterialTheme.typography.titleSmall)
                Text(statusName(item.status), Modifier.testTag("verification.status.${item.id}"))
                Text(stringResource(R.string.verification_sent, displayDate(item.submittedAt)), style = MaterialTheme.typography.bodySmall)
                Text(item.id, style = MaterialTheme.typography.bodySmall)
                if (item.expiresAt.isNotEmpty() && (item.status == "approved" || item.status == "expired")) {
                    Text(stringResource(if (item.status == "approved") R.string.verification_expires else R.string.verification_expired_on,
                        displayDate(item.expiresAt)), Modifier.testTag("verification.expires.${item.id}"))
                }
                record.appeals.filter { it.applicationId == item.id }.forEach { appeal ->
                    Text(stringResource(R.string.verification_appeal_status, statusName(appeal.status)), Modifier.testTag("verification.appealStatus"))
                    if (appeal.note.isNotEmpty()) Text(stringResource(R.string.verification_reason, appeal.note))
                }
                if (state.renewing == item.id) Announced(R.string.verification_renewing, "verification.renewing")
                else if (record.canRenew(item)) OutlinedButton(onClick = { actions.renew(item) }, enabled = idle,
                    modifier = Modifier.testTag("verification.renew.${item.id}")) { Text(stringResource(R.string.verification_renew)) }
                if (state.appealing == item.id) AppealForm(state, actions)
                else if (record.canAppeal(item)) OutlinedButton(onClick = { actions.startAppeal(item) }, enabled = idle,
                    modifier = Modifier.testTag("verification.appeal.${item.id}")) { Text(stringResource(R.string.verification_appeal_start)) }
            }
        }
    }
}

@Composable
private fun AppealForm(state: VerificationState, actions: VerificationActions) {
    val idle = !state.busy
    Field(state.appealReason, R.string.verification_appeal_reason, idle, "verification.appealReason", lines = 3, change = actions::editAppeal)
    Button(onClick = actions::appeal, enabled = idle && state.appealReason.isNotBlank(), modifier = Modifier.testTag("verification.appealSubmit")) {
        Text(stringResource(R.string.verification_appeal_submit))
    }
    TextButton(onClick = { actions.startAppeal(null) }, enabled = idle, modifier = Modifier.testTag("verification.appealCancel")) {
        Text(stringResource(R.string.verification_cancel))
    }
}

@Composable
private fun ScopePicker(state: VerificationState, did: String, subject: Subject, scope: Scope, tag: String, choose: (Scope) -> Unit) {
    val idle = !state.busy
    val organizations = state.organizations.filter { it.canApplyFor(subject) }
    if (organizations.isEmpty()) {
        Text(stringResource(if (subject == Subject.ORGANIZATION) R.string.verification_needs_admin else R.string.verification_needs_steward),
            Modifier.testTag("$tag.noOrganization"))
        return
    }
    Text(stringResource(R.string.verification_organization))
    ChoiceMenu(scope.organizationId, organizations.map { it.id }, { id ->
        organizations.find { it.id == id }?.profile?.name ?: stringResource(R.string.verification_choose_organization)
    }, idle, "$tag.organization") { choose(Scope(it)) }
    if (subject != Subject.RESOURCE) return
    val listings = state.listings(scope, did) ?: return
    if (listings.isEmpty()) {
        Text(stringResource(R.string.verification_no_listings), Modifier.testTag("$tag.noListing"))
        return
    }
    Text(stringResource(R.string.verification_listing))
    ChoiceMenu(scope.resourceUri, listings.map { it.uri }, { uri ->
        listings.find { it.uri == uri }?.name ?: stringResource(R.string.verification_choose_listing)
    }, idle, "$tag.listing") { choose(Scope(scope.organizationId, it)) }
}

@Composable
private fun ApplicationForm(state: VerificationState, did: String, files: List<Attachment>, actions: VerificationActions,
    evidence: @Composable () -> Unit) {
    val idle = !state.busy
    val draft = state.draft
    Heading(R.string.verification_apply)
    Text(stringResource(R.string.verification_subject))
    ChoiceMenu(draft.subject, Subject.entries, { subjectName(it) }, idle, "verification.subject") { actions.edit(draft.copy(subject = it)) }
    if (draft.subject != Subject.VOLUNTEER) {
        ScopePicker(state, did, draft.subject, draft.scope, "verification.scope") { actions.edit(draft.copy(scope = it)) }
    }
    Field(draft.label, R.string.verification_label, idle, "verification.label") { actions.edit(draft.copy(label = it)) }
    Field(draft.issuer, R.string.verification_issuer, idle, "verification.issuer") { actions.edit(draft.copy(issuer = it)) }
    evidence()
    Text(stringResource(R.string.verification_file))
    ChoiceMenu(draft.attachmentId.orEmpty(), listOf("") + files.map { it.id }, { id ->
        files.find { it.id == id }?.name ?: stringResource(R.string.verification_no_file)
    }, idle, "verification.file") { actions.edit(draft.copy(attachmentId = it.ifEmpty { null })) }
    Field(draft.notes, R.string.verification_notes, idle, "verification.notes", lines = 3) { actions.edit(draft.copy(notes = it)) }
    Button(onClick = actions::apply, enabled = idle && draft.label.isNotBlank() && state.allows(draft.subject, draft.scope, did),
        modifier = Modifier.testTag("verification.submit")) { Text(stringResource(R.string.verification_submit)) }
}

// This keyboard type shows the text but asks the keyboard not to learn, suggest or send it on.
private val privateKeyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password)

@Composable
private fun AddressForm(state: VerificationState, did: String, actions: VerificationActions) {
    val idle = !state.busy
    val address = state.address
    Heading(R.string.verification_address)
    Text(stringResource(R.string.verification_address_help), Modifier.testTag("verification.address.help"))
    Text(stringResource(R.string.verification_address_public), Modifier.testTag("verification.address.warning"))
    ScopePicker(state, did, Subject.RESOURCE, state.addressScope, "verification.address", actions::chooseAddressScope)
    // Without a listing to ask for there is no reason to type an address.
    if (!state.allows(Subject.RESOURCE, state.addressScope, did)) return
    Field(address.street, R.string.verification_street, idle, "verification.address.street", keyboard = privateKeyboard) {
        actions.editAddress(address.copy(street = it))
    }
    Field(address.latitude, R.string.verification_latitude, idle, "verification.address.latitude",
        stringResource(R.string.verification_degrees, -90, 90), error = address.latitude.isNotBlank() && address.latitudeValue == null,
        keyboard = privateKeyboard) { actions.editAddress(address.copy(latitude = it)) }
    Field(address.longitude, R.string.verification_longitude, idle, "verification.address.longitude",
        stringResource(R.string.verification_degrees, -180, 180), error = address.longitude.isNotBlank() && address.longitudeValue == null,
        keyboard = privateKeyboard) { actions.editAddress(address.copy(longitude = it)) }
    CheckRow(stringResource(R.string.verification_confidential), address.confidential, "verification.address.confidential", idle) {
        actions.editAddress(address.copy(confidential = it))
    }
    Button(onClick = actions::requestAddress, enabled = idle && address.complete, modifier = Modifier.testTag("verification.address.submit")) {
        Text(stringResource(R.string.verification_address_submit))
    }
}

/** What became of a request. The address itself is not shown: the app does not keep what the server sends of it. */
@Composable
private fun AddressCard(state: VerificationState, item: AddressRequest) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.name(item.organizationId, item.resourceUri), style = MaterialTheme.typography.titleSmall)
            Text(statusName(item.status), Modifier.testTag("verification.address.status.${item.id}"))
            if (item.status == "approved" && item.expiresAt.isNotEmpty()) {
                Text(stringResource(R.string.verification_address_expires, displayDate(item.expiresAt)))
            }
            if (item.reason.isNotEmpty()) Text(stringResource(R.string.verification_reason, item.reason))
        }
    }
}
