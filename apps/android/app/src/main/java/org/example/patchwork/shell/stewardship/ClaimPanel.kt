package org.example.patchwork.shell.stewardship

import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthViewModel
import org.example.patchwork.shell.listingeditor.listingEditor
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.ui.ChoiceMenu

/** The claim part of a listing page, for whoever is signed in. */
@Composable
fun ListingClaim(uri: String, claimStatus: String, reload: () -> Unit) {
    val auth: AuthViewModel = viewModel()
    val member = auth.member
    if (member == null) {
        // Until the saved session has been checked, nobody can say who this is.
        if (claimStatus == "unclaimed" && !auth.busy) {
            Text(stringResource(R.string.stewardship_sign_in), Modifier.testTag("claim.signIn"))
        }
        return
    }
    // Kept with the member, so signing out clears it.
    val model: ClaimViewModel = viewModel(viewModelStoreOwner = member) {
        ClaimViewModel(member.did, StewardshipApi(member.api), OrganizationsApi(member.api))
    }
    // A saved change is read again, so the page shows what was published.
    val editor = listingEditor(member)
    val closed = editor.state.uri == null
    LaunchedEffect(closed) { if (closed && editor.takeSaved(uri)) reload() }
    val activity = LocalContext.current as? Activity
    // A session that cannot be checked right now hides the section but keeps what was typed.
    val ready = auth.state.phase == AuthPhase.READY
    LaunchedEffect(model, uri, ready) { if (ready) model.show(uri) }
    DisposableEffect(model, uri) { onDispose { if (activity?.isChangingConfigurations != true) model.forget() } }
    if (ready && model.state.uri == uri) ClaimPanel(model.state, claimStatus, model) { editor.open(uri) }
}

@Composable
fun ClaimPanel(state: ClaimState, claimStatus: String, actions: ClaimActions, edit: () -> Unit = {}) {
    val idle = !state.busy
    val claims = state.claims.orEmpty()
    if (claimStatus == "claimed") {
        // The server does not say which organization holds it, only what became of the member's own claims.
        if (state.claims != null && claims.none { it.status == "approved" }) Taken()
        Text(stringResource(R.string.stewardship_manage_hint))
    } else if (claimStatus != "unclaimed") {
        Text(stringResource(R.string.stewardship_claim_unknown), Modifier.testTag("claim.unknown"))
    } else if (state.taken) Taken()
    claims.forEach { ClaimSummary(it) }
    if (claimStatus == "claimed" && claims.any { it.mayEdit }) Button(onClick = edit, enabled = idle,
        modifier = Modifier.fillMaxWidth().testTag("claim.edit")) { Text(stringResource(R.string.listing_editor_edit)) }
    state.loadFailure?.let {
        Text(stringResource(it), Modifier.testTag("claim.error"))
        OutlinedButton(onClick = actions::retry, enabled = idle, modifier = Modifier.testTag("claim.retry")) {
            Text(stringResource(R.string.stewardship_retry))
        }
    }
    if (claimStatus == "unclaimed" && !state.taken) {
        if (!state.formOpen) Button(onClick = actions::start, enabled = idle,
            modifier = Modifier.fillMaxWidth().testTag("claim.start")) { Text(stringResource(R.string.stewardship_claim)) }
        else ClaimForm(state, actions)
    }
    state.notice?.let { Text(stringResource(it), Modifier.testTag("claim.notice")) }
}

@Composable
private fun Taken() {
    Text(stringResource(R.string.stewardship_taken), Modifier.testTag("claim.taken"))
}

/** One of the member's claims: who it is for, where it stands and why. */
@Composable
internal fun ClaimSummary(claim: Claim) {
    Column(Modifier.fillMaxWidth().testTag("claim.row"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.stewardship_line, claim.organizationName, stringResource(when (claim.status) {
            "pending" -> R.string.stewardship_pending
            "approved" -> R.string.stewardship_approved
            "denied" -> R.string.stewardship_denied
            "revoked" -> R.string.stewardship_revoked
            else -> R.string.stewardship_status_unknown
        })), style = MaterialTheme.typography.titleSmall)
        if (claim.reason.isNotEmpty()) Text(stringResource(R.string.stewardship_reason, claim.reason))
    }
}

@Composable
private fun ClaimForm(state: ClaimState, actions: ClaimActions) {
    val idle = !state.busy
    Text(stringResource(R.string.stewardship_representative))
    if (state.busy) Text(stringResource(R.string.stewardship_loading), Modifier.testTag("claim.loading"))
    val chosen = state.chosen
    if (chosen != null) {
        Text(stringResource(R.string.stewardship_organization))
        ChoiceMenu(chosen.id, state.choices.map { it.id },
            { id -> state.choices.find { it.id == id }?.profile?.name.orEmpty() }, idle, "claim.organization",
            actions::chooseOrganization)
        val length = state.evidence.trim().length
        // No rememberSaveable: the evidence is private and stays in the view model.
        OutlinedTextField(state.evidence, actions::editEvidence, enabled = idle, minLines = 4,
            isError = state.evidence.isNotEmpty() && length !in MIN_EVIDENCE..MAX_EVIDENCE,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            label = { Text(stringResource(R.string.stewardship_evidence)) },
            supportingText = { Text(stringResource(R.string.stewardship_evidence_limit, MIN_EVIDENCE, MAX_EVIDENCE)) },
            modifier = Modifier.fillMaxWidth().testTag("claim.evidence"))
        Text(stringResource(R.string.stewardship_evidence_help))
        Button(onClick = actions::submit, enabled = idle && length in MIN_EVIDENCE..MAX_EVIDENCE,
            modifier = Modifier.fillMaxWidth().testTag("claim.submit")) { Text(stringResource(R.string.stewardship_submit)) }
    } else if (state.organizations != null) {
        Text(stringResource(if (state.organizations.isEmpty()) R.string.stewardship_join else R.string.stewardship_all_pending),
            Modifier.testTag("claim.none"))
    }
    TextButton(onClick = actions::cancel, enabled = idle, modifier = Modifier.testTag("claim.cancel")) {
        Text(stringResource(R.string.stewardship_cancel))
    }
}
