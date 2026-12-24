package org.example.patchwork.shell.stewardship

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.shareUrl
import org.example.patchwork.shell.listingeditor.listingEditor
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.organizations.OrganizationsApi
import org.example.patchwork.shell.organizations.canAdminister
import org.example.patchwork.shell.organizations.roleName
import org.example.patchwork.shell.organizations.shortened
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayDate

val stewardshipScreen = MemberScreen("stewardship", R.string.stewardship_title) { StewardshipScreen(it) }

@Composable
fun StewardshipScreen(member: Member) {
    val model: StewardshipViewModel = viewModel {
        StewardshipViewModel(member.did, StewardshipApi(member.api), OrganizationsApi(member.api))
    }
    // Roles, decisions and dates can have changed since the screen was last open.
    LaunchedEffect(Unit) { model.reload() }
    val editor = listingEditor(member)
    StewardshipPanel(model.state, member.did, model, editor::open)
}

@Composable
fun StewardshipPanel(state: StewardshipState, did: String, actions: StewardshipActions,
    edit: (uri: String) -> Unit = {}, clock: () -> Instant = Instant::now) {
    val idle = !state.busy
    state.notice?.let { Text(stringResource(it), Modifier.testTag("stewardship.notice")) }
    if (state.busy) Text(stringResource(R.string.stewardship_loading), Modifier.testTag("stewardship.loading"))
    state.loadFailure?.let {
        Text(stringResource(it), Modifier.testTag("stewardship.error"))
        Button(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("stewardship.retry")) {
            Text(stringResource(R.string.stewardship_retry))
        }
    }
    Stewarded(state, did, actions, clock)
    Claims(state.claims, edit)
}

@Composable
private fun Heading(text: Int) {
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Stewarded(state: StewardshipState, did: String, actions: StewardshipActions, clock: () -> Instant) {
    val idle = !state.busy
    var confirming by remember { mutableStateOf<String?>(null) }
    Heading(R.string.stewardship_stewarded)
    val organizations = state.organizations ?: return
    val selected = state.selected ?: run {
        Text(stringResource(R.string.stewardship_no_organizations), Modifier.testTag("stewardship.noOrganizations"))
        return
    }
    Text(stringResource(R.string.stewardship_organization))
    ChoiceMenu(selected.id, organizations.map { it.id },
        { id -> organizations.find { it.id == id }?.profile?.name.orEmpty() }, idle, "stewardship.organization",
        actions::select)
    Text(stringResource(R.string.organizations_role, roleName(selected.role)), Modifier.testTag("stewardship.role"))
    val holdings = state.holdings?.takeIf { it.organizationId == selected.id } ?: return
    val names = holdings.resources.associate { it.uri to it.name }
    if (holdings.stewardships.isEmpty()) {
        Text(stringResource(R.string.stewardship_none), Modifier.testTag("stewardship.empty"))
    }
    holdings.stewardships.forEach { item ->
        val name = names[item.resourceUri] ?: item.resourceUri
        StewardshipCard(item, name, item.standing(clock()), item.stewardDid == did,
            selected.canReconfirm(item, did), idle) { confirming = item.id }
    }
    // Looked up again, so a role or date that changed while the question was open takes the question away.
    holdings.stewardships.find { it.id == confirming }?.takeIf { selected.canReconfirm(it, did) }?.let { item ->
        Confirmation(names[item.resourceUri] ?: item.resourceUri, idle, { confirming = null }) {
            confirming = null
            actions.reconfirm(item)
        }
    }
    if (selected.canAdminister) Assign(state, holdings, did, actions)
}

@Composable
private fun StewardshipCard(item: Stewardship, name: String, standing: Standing, mine: Boolean, mayReconfirm: Boolean,
    idle: Boolean, reconfirm: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("stewardship.row")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            val due = displayDate(item.dueAt)
            Text(when (standing) {
                Standing.CURRENT -> stringResource(R.string.stewardship_current, due)
                Standing.DUE -> stringResource(R.string.stewardship_due, due)
                Standing.EXPIRED -> stringResource(R.string.stewardship_expired, due)
                Standing.REVOKED -> stringResource(R.string.stewardship_withdrawn)
                Standing.UNKNOWN -> stringResource(R.string.stewardship_status_unknown)
            }, Modifier.testTag("stewardship.standing.${item.id}"))
            if (mine) Text(stringResource(R.string.stewardship_yours))
            if (mayReconfirm) OutlinedButton(onClick = reconfirm, enabled = idle,
                modifier = Modifier.testTag("stewardship.reconfirm.${item.id}")) {
                Text(stringResource(R.string.stewardship_reconfirm))
            } else if (standing != Standing.REVOKED && standing != Standing.UNKNOWN) {
                Text(stringResource(R.string.stewardship_reconfirm_forbidden))
            }
        }
    }
}

/** Reconfirming is a public statement, so it is asked for first. */
@Composable
private fun Confirmation(name: String, idle: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, modifier = Modifier.testTag("stewardship.confirm"),
        title = { Text(stringResource(R.string.stewardship_confirm_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.stewardship_confirm_text, name))
            }
        },
        confirmButton = {
            TextButton(onClick = confirm, enabled = idle, modifier = Modifier.testTag("stewardship.confirm.yes")) {
                Text(stringResource(R.string.stewardship_reconfirm))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("stewardship.confirm.no")) {
                Text(stringResource(R.string.stewardship_cancel))
            }
        })
}

@Composable
private fun Assign(state: StewardshipState, holdings: Holdings, did: String, actions: StewardshipActions) {
    val idle = !state.busy
    Heading(R.string.stewardship_assign)
    if (holdings.resources.isEmpty()) {
        Text(stringResource(R.string.stewardship_no_resources), Modifier.testTag("stewardship.noResources"))
        return
    }
    val resource = holdings.resources.find { it.uri == state.resourceUri }
    val stewards = holdings.members.filter { it.canSteward }
    val steward = stewards.find { it.did == state.stewardDid }
    Text(stringResource(R.string.stewardship_resource))
    ChoiceMenu(resource?.uri.orEmpty(), holdings.resources.map { it.uri }, { uri ->
        val choice = holdings.resources.find { it.uri == uri }
        if (choice == null) stringResource(R.string.stewardship_choose_resource)
        else if (choice.stewarded) stringResource(R.string.stewardship_has_steward, choice.name)
        else choice.name
    }, idle, "stewardship.resource", actions::chooseResource)
    Text(stringResource(R.string.stewardship_steward))
    ChoiceMenu(steward?.did.orEmpty(), stewards.map { it.did }, { account ->
        val choice = stewards.find { it.did == account }
        if (choice == null) stringResource(R.string.stewardship_choose_steward)
        else if (account == did) stringResource(R.string.stewardship_you, roleName(choice.role))
        else stringResource(R.string.stewardship_line,
            holdings.handles[account]?.let { "@$it" } ?: shortened(account), roleName(choice.role))
    }, idle, "stewardship.steward", actions::chooseSteward)
    Button(onClick = actions::assign, enabled = idle && resource != null && steward != null, modifier = Modifier.testTag("stewardship.assign")) {
        Text(stringResource(R.string.stewardship_assign_action))
    }
}

@Composable
private fun Claims(claims: List<Claim>?, edit: (uri: String) -> Unit) {
    val links = LocalUriHandler.current
    Heading(R.string.stewardship_claims)
    Text(stringResource(R.string.stewardship_claims_track))
    if (claims == null) return
    if (claims.isEmpty()) Text(stringResource(R.string.stewardship_claims_empty), Modifier.testTag("claim.empty"))
    claims.forEach { claim ->
        ClaimSummary(claim)
        Text(stringResource(R.string.stewardship_evidence), style = MaterialTheme.typography.labelLarge)
        Text(claim.evidence)
        if (claim.mayEdit) OutlinedButton(onClick = { edit(claim.resourceUri) },
            modifier = Modifier.testTag("claim.edit.${claim.id}")) { Text(stringResource(R.string.listing_editor_edit)) }
        TextButton(onClick = { runCatching { links.openUri(shareUrl(BuildConfig.WEB_ORIGIN, claim.resourceUri)) } },
            modifier = Modifier.testTag("claim.view.${claim.id}")) {
            Text(stringResource(R.string.stewardship_view_resource))
        }
        HorizontalDivider()
    }
}
