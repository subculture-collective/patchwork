package org.example.patchwork.shell.organizations

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayTime

@Composable
fun OrganizationsScreen(member: Member) {
    val model: OrganizationsViewModel = viewModel { OrganizationsViewModel(OrganizationsApi(member.api)) }
    val activity = LocalContext.current as? Activity
    // Roles can have changed since the screen was last open.
    LaunchedEffect(Unit) { model.reload() }
    DisposableEffect(model) { onDispose { if (activity?.isChangingConfigurations != true) model.forgetCodes() } }
    BackHandler(enabled = model.state.open != null) { model.open(null) }
    OrganizationsPanel(model.state, model)
}

@Composable
fun OrganizationsPanel(state: OrganizationsState, actions: OrganizationsActions) {
    Notice(state, OrganizationsArea.TOP)
    if (state.busy) Text(stringResource(R.string.organizations_loading), Modifier.testTag("organizations.loading"))
    state.loadFailure?.let {
        Text(stringResource(it), Modifier.testTag("organizations.error"))
        Button(onClick = actions::reload, enabled = !state.busy, modifier = Modifier.testTag("organizations.retry")) {
            Text(stringResource(R.string.organizations_retry))
        }
    }
    val open = state.open
    if (open == null) MyOrganizations(state, actions) else OpenOrganization(open, state, actions)
}

@Composable
private fun Notice(state: OrganizationsState, area: OrganizationsArea) {
    state.notice?.takeIf { it.area == area }?.let {
        Text(stringResource(it.text), Modifier.testTag("organizations.notice"))
    }
}

@Composable
private fun Heading(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun MyOrganizations(state: OrganizationsState, actions: OrganizationsActions) {
    val idle = !state.busy
    Heading(R.string.organizations_mine)
    if (state.organizations?.isEmpty() == true) {
        Text(stringResource(R.string.organizations_none), Modifier.testTag("organizations.empty"))
    }
    state.organizations?.forEach { organization ->
        OutlinedCard(onClick = { actions.open(organization.id) }, enabled = idle,
            modifier = Modifier.fillMaxWidth().testTag("organizations.row")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(organization.profile.name, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.organizations_role, roleName(organization.role)))
            }
        }
    }

    Heading(R.string.organizations_join)
    // The code works like a password: the keyboard must not learn or suggest it.
    OutlinedTextField(state.token, actions::editToken, enabled = idle, singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        label = { Text(stringResource(R.string.organizations_token)) },
        modifier = Modifier.fillMaxWidth().testTag("organizations.token"))
    Button(onClick = actions::accept, enabled = idle && state.token.isNotBlank(),
        modifier = Modifier.testTag("organizations.accept")) { Text(stringResource(R.string.organizations_accept)) }
    Notice(state, OrganizationsArea.JOIN)

    Heading(R.string.organizations_create)
    val name = state.name.trim()
    val nameTooLong = name.length > MAX_NAME
    val descriptionTooLong = state.description.trim().length > MAX_DESCRIPTION
    OutlinedTextField(state.name, actions::editName, enabled = idle, singleLine = true, isError = nameTooLong,
        label = { Text(stringResource(R.string.organizations_name)) },
        supportingText = { Text(stringResource(R.string.organizations_name_limit, MAX_NAME)) },
        modifier = Modifier.fillMaxWidth().testTag("organizations.name"))
    OutlinedTextField(state.description, actions::editDescription, enabled = idle, minLines = 3, isError = descriptionTooLong,
        label = { Text(stringResource(R.string.organizations_description_label)) },
        supportingText = { Text(stringResource(R.string.organizations_description_limit, MAX_DESCRIPTION)) },
        modifier = Modifier.fillMaxWidth().testTag("organizations.description"))
    Button(onClick = actions::create, enabled = idle && name.isNotEmpty() && !nameTooLong && !descriptionTooLong,
        modifier = Modifier.testTag("organizations.create")) { Text(stringResource(R.string.organizations_create_action)) }
    Notice(state, OrganizationsArea.CREATE)
}

@Composable
private fun OpenOrganization(organization: MyOrganization, state: OrganizationsState, actions: OrganizationsActions) {
    val idle = !state.busy
    TextButton(onClick = { actions.open(null) }, modifier = Modifier.testTag("organizations.back")) {
        Text(stringResource(R.string.organizations_back))
    }
    OrganizationProfile(organization.profile)
    Text(stringResource(R.string.organizations_role, roleName(organization.role)), Modifier.testTag("organizations.role"))
    val roster = state.roster?.takeIf { it.organizationId == organization.id }
    Notice(state, OrganizationsArea.MEMBERS)
    if (roster != null) {
        Heading(R.string.organizations_members)
        roster.members.forEach { member -> MemberRow(organization, member, roster.handles[member.did], idle, actions) }
    }
    if (!organization.canAdminister) return
    if (roster != null) {
        Heading(R.string.organizations_invite)
        Text(stringResource(R.string.organizations_invitee_hint))
        OutlinedTextField(state.invitee, actions::editInvitee, enabled = idle, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            label = { Text(stringResource(R.string.organizations_invitee)) },
            modifier = Modifier.fillMaxWidth().testTag("organizations.invitee"))
        state.found?.let {
            Text(stringResource(R.string.organizations_found, it.handle?.let { handle -> "@$handle" } ?: it.did),
                Modifier.testTag("organizations.lookup"))
        }
        state.lookup?.let { Text(stringResource(it), Modifier.testTag("organizations.lookup")) }
        Text(stringResource(R.string.organizations_invite_role))
        ChoiceMenu(state.inviteRole, invitationRoles, { roleName(it) }, idle, "organizations.inviteRole",
            actions::chooseInviteRole)
        Button(onClick = actions::invite, enabled = idle && state.found != null,
            modifier = Modifier.testTag("organizations.invite")) {
            Text(stringResource(R.string.organizations_create_invitation))
        }
    }
    // Kept in view even if the list could not be reloaded: the code is only shown once.
    Notice(state, OrganizationsArea.INVITE)
    state.code?.let { InvitationCode(it) }
}

@Composable
private fun MemberRow(organization: MyOrganization, member: OrganizationMember, handle: String?, idle: Boolean,
    actions: OrganizationsActions) {
    val account = handle?.let { "@$it" } ?: shortened(member.did)
    Column(Modifier.fillMaxWidth().testTag("organizations.member"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.organizations_member_line, account, roleName(member.role)))
        if (organization.canManage(member)) {
            Text(stringResource(R.string.organizations_role_for, account))
            ChoiceMenu(member.role, organization.assignableRoles, { roleName(it) }, idle,
                "organizations.role.${member.did}") { actions.changeRole(member, it) }
            OutlinedButton(onClick = { actions.remove(member) }, enabled = idle,
                modifier = Modifier.testTag("organizations.remove.${member.did}")) {
                Text(stringResource(R.string.organizations_remove, account))
            }
        }
        HorizontalDivider()
    }
}

/** Shown as text that cannot be selected, so the only way to copy it marks it as sensitive. */
@Composable
private fun InvitationCode(code: String) {
    val context = LocalContext.current
    val label = stringResource(R.string.organizations_one_time_token)
    Text(label)
    Text(code, Modifier.testTag("organizations.code"), style = MaterialTheme.typography.bodyLarge)
    OutlinedButton(onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(sensitiveClip(label, code))
    }, modifier = Modifier.testTag("organizations.copy")) { Text(stringResource(R.string.organizations_copy)) }
}

/** A clip the system hides from previews and keyboard suggestions. Older Android versions ignore the mark. */
@SuppressLint("InlinedApi")
internal fun sensitiveClip(label: String, secret: String): ClipData = ClipData.newPlainText(label, secret).apply {
    description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
}

/** What the web shows about an organization, for members and for anyone browsing. */
@Composable
internal fun OrganizationProfile(profile: OrganizationProfileInfo) {
    val links = LocalUriHandler.current
    Text(profile.name, style = MaterialTheme.typography.headlineSmall)
    if (profile.description.isNotEmpty()) Text(profile.description)
    Text(stringResource(R.string.organizations_origin, stringResource(when (profile.origin) {
        "synthetic" -> R.string.organizations_origin_synthetic
        "sourced-public" -> R.string.organizations_origin_sourced
        "visitor-created" -> R.string.organizations_origin_visitor
        else -> R.string.discovery_origin_unknown
    })))
    if (Regex("https?://.+").matches(profile.sourceUrl)) {
        TextButton(onClick = { runCatching { links.openUri(profile.sourceUrl) } },
            modifier = Modifier.testTag("organizations.source")) { Text(stringResource(R.string.organizations_source)) }
    }
    if (profile.verifiedAt.isNotEmpty()) Text(stringResource(R.string.discovery_verified, displayTime(profile.verifiedAt)))
    // The server's sentence says the same, in English only.
    if (profile.nonEndorsement.isNotEmpty()) Text(stringResource(R.string.discovery_non_participation))
}

@Composable
internal fun roleName(role: String): String = stringResource(when (role) {
    "owner" -> R.string.organizations_owner
    "admin" -> R.string.organizations_admin
    "steward" -> R.string.organizations_steward
    "member" -> R.string.organizations_member
    else -> R.string.organizations_role_unknown
})

/** The web's short form of an account without a handle. */
internal fun shortened(did: String): String {
    val (prefix, id) = Regex("(did:[a-z]+:)(.+)").matchEntire(did)?.destructured ?: return did
    return if (id.length > 12) "$prefix${id.take(4)}…${id.takeLast(4)}" else did
}
