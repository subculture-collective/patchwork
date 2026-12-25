package org.example.patchwork.shell.ownlistings

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthViewModel
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.discovery.categoryLabels
import org.example.patchwork.shell.discovery.directoryCategories
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.saved.LocalSaveMember
import org.example.patchwork.shell.ui.ChoiceMenu

/** The signed-in member's own listing in progress. Kept with the member, so signing out clears it. */
@Composable
fun ownListings(member: Member): OwnListingViewModel {
    val app = LocalContext.current.applicationContext
    return viewModel(viewModelStoreOwner = member) {
        OwnListingViewModel(OwnListingsApi(member.api, member.did), { bundledGeography(app.assets) })
    }
}

/** Above the results in the directory, where the web has its form. */
@Composable
fun AddListing(postalCode: String, countyId: String) {
    val member = LocalSaveMember.current
    if (member == null) {
        Text(stringResource(R.string.own_listings_sign_in), Modifier.testTag("ownListing.signIn"))
        return
    }
    val model = ownListings(member)
    OutlinedButton(onClick = { model.add(postalCode, countyId) },
        modifier = Modifier.fillMaxWidth().testTag("ownListing.add")) {
        Text(stringResource(R.string.own_listings_add))
    }
}

/** On a listing's page, for the account that published it. Anyone else sees nothing. */
@Composable
fun OwnListingEntry(uri: String) {
    val member = LocalSaveMember.current ?: return
    if (!isOwnListing(uri, member.did)) return
    val model = ownListings(member)
    if (uri in model.state.removed) {
        Text(stringResource(R.string.own_listings_deleted), Modifier.testTag("ownListing.removed"))
        return
    }
    Text(stringResource(R.string.own_listings_yours))
    OutlinedButton(onClick = { model.edit(uri) }, modifier = Modifier.fillMaxWidth().testTag("ownListing.edit")) {
        Text(stringResource(R.string.own_listings_edit))
    }
    OutlinedButton(onClick = { model.remove(uri) }, modifier = Modifier.fillMaxWidth().testTag("ownListing.delete")) {
        Text(stringResource(R.string.own_listings_delete))
    }
}

/**
 * Put once above the tabs, so the form stays while the page that opened it reloads, and the only ways out of it
 * are its own, which ask about unsaved text.
 */
@Composable
fun OwnListingHost() {
    val member = viewModel<AuthViewModel>().member ?: return
    val model = ownListings(member)
    OwnListingDialog(model.state, model)
}

/** A question for a delete, and the form over the whole screen for the rest. */
@Composable
fun OwnListingDialog(state: OwnListingState, actions: OwnListingActions) {
    when (state.task) {
        null -> return
        OwnTask.DELETE -> DeleteQuestion(state, actions)
        else -> Dialog(onDismissRequest = actions::close,
            properties = DialogProperties(dismissOnClickOutside = false)) {
            // Stretched as a window, so the form is measured by the room the window has, as the listing editor's is.
            val window = (LocalView.current.parent as DialogWindowProvider).window
            SideEffect { window.setLayout(MATCH_PARENT, MATCH_PARENT) }
            Surface(Modifier.fillMaxSize()) {
                OwnListingPanel(state, actions, Modifier.verticalScroll(rememberScrollState()).padding(24.dp))
            }
        }
    }
}

@Composable
fun OwnListingPanel(state: OwnListingState, actions: OwnListingActions, modifier: Modifier = Modifier) {
    val adding = state.task == OwnTask.ADD
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(if (adding) R.string.own_listings_add else R.string.own_listings_edit),
            Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        if (state.done != null) {
            Done(state.done)
            CloseButton(state, actions)
            return@Column
        }
        state.loadFailure?.let {
            Text(stringResource(it), Modifier.testTag("ownListing.error"))
            Button(onClick = actions::retry, enabled = !state.busy, modifier = Modifier.testTag("ownListing.retry")) {
                Text(stringResource(R.string.own_listings_retry))
            }
        }
        val form = adding || state.current != null
        if (form) {
            if (adding) Text(stringResource(R.string.own_listings_public_note), Modifier.testTag("ownListing.public"))
            OwnField.entries.forEach { Field(it, state, actions) }
        }
        // Next to the buttons, where the person is looking when an answer arrives.
        if (state.busy) Text(stringResource(when {
            !state.sending -> R.string.own_listings_loading
            adding -> R.string.own_listings_publishing
            else -> R.string.own_listings_saving
        }), Modifier.testTag("ownListing.busy"))
        state.notice?.let { Notice(it) }
        if (state.unconfirmed && !state.busy) Text(stringResource(
            if (adding) R.string.own_listings_unconfirmed_publish else R.string.own_listings_unconfirmed_save),
            Modifier.testTag("ownListing.unconfirmed"))
        if (form) Button(onClick = actions::submit, enabled = !state.busy && !state.stuck,
            modifier = Modifier.fillMaxWidth().testTag("ownListing.submit")) {
            Text(stringResource(if (adding) R.string.own_listings_publish else R.string.own_listings_save))
        }
        CloseButton(state, actions)
    }
    if (state.asking) DiscardQuestion(state, actions)
}

@Composable
private fun CloseButton(state: OwnListingState, actions: OwnListingActions) {
    OutlinedButton(onClick = actions::close, enabled = !state.sending,
        modifier = Modifier.fillMaxWidth().testTag("ownListing.close")) {
        Text(stringResource(if (state.dirty) R.string.own_listings_cancel else R.string.own_listings_close))
    }
}

@Composable
private fun Done(done: OwnDone) {
    Text(stringResource(when (done) {
        OwnDone.PUBLISHED -> R.string.own_listings_published
        OwnDone.SAVED -> R.string.own_listings_saved
        OwnDone.DELETED -> R.string.own_listings_deleted
    }), Modifier.testTag("ownListing.done").semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Notice(text: Int) {
    Text(stringResource(text), Modifier.testTag("ownListing.notice").semantics { liveRegion = LiveRegionMode.Polite })
}

/** The words for a field's value. A category and a status are stored as the server's words for them. */
@Composable
private fun shown(field: OwnField, value: String): String = when (field) {
    OwnField.CATEGORY -> stringResource(categoryLabels[value] ?: R.string.category_unknown)
    OwnField.STATUS -> stringResource(when (value) {
        "open" -> R.string.own_listings_status_open
        "limited" -> R.string.own_listings_status_limited
        "closed" -> R.string.own_listings_status_closed
        else -> R.string.own_listings_status_unknown
    })
    else -> value.ifEmpty { stringResource(R.string.own_listings_nothing) }
}

@Composable
private fun Field(field: OwnField, state: OwnListingState, actions: OwnListingActions) {
    val value = state.draft[field].orEmpty()
    val problem = state.problems[field]
    val published = state.published?.get(field)?.takeIf { it != value }?.let {
        stringResource(R.string.own_listings_published_now, shown(field, it))
    }
    val tag = "ownListing.${field.name.lowercase()}"
    if (field == OwnField.WEBSITE) Text(stringResource(R.string.own_listings_contact_help))
    if (field == OwnField.LATITUDE) {
        Text(stringResource(R.string.own_listings_location_help), Modifier.testTag("ownListing.locationHelp"))
        if (state.fromSearch) Text(stringResource(R.string.own_listings_from_search),
            Modifier.testTag("ownListing.fromSearch"))
    }
    if (field == OwnField.CATEGORY || field == OwnField.STATUS) {
        val label = stringResource(field.label)
        Column {
            Text(label)
            ChoiceMenu(value, if (field == OwnField.CATEGORY) directoryCategories else operationalStatuses,
                { shown(field, it) }, !state.sending, tag, label) { actions.change(field, it) }
            published?.let { Text(it, Modifier.testTag("$tag.published")) }
        }
        return
    }
    val long = field == OwnField.HOURS || field == OwnField.ELIGIBILITY
    val error = problem?.let {
        when (it) {
            OwnProblem.MISSING -> stringResource(R.string.own_listings_missing)
            OwnProblem.TOO_LONG -> stringResource(R.string.own_listings_too_long, field.limit ?: 0)
            OwnProblem.NOT_A_LINK -> stringResource(R.string.own_listings_not_a_link)
            OwnProblem.NO_CONTACT -> stringResource(R.string.own_listings_contact_help)
            OwnProblem.PHONE_LENGTH -> stringResource(R.string.own_listings_length, 7, 32)
            OwnProblem.LATITUDE -> stringResource(R.string.own_listings_latitude_range)
            OwnProblem.LONGITUDE -> stringResource(R.string.own_listings_longitude_range)
            OwnProblem.PRECISION -> stringResource(R.string.own_listings_precision_range)
        }
    }
    val below = listOfNotNull(error, published).joinToString("\n")
    // No rememberSaveable: unsaved text stays in the view model.
    OutlinedTextField(value, { actions.change(field, it) }, enabled = !state.sending, isError = error != null,
        singleLine = !long, minLines = if (long) 2 else 1,
        keyboardOptions = when (field) {
            OwnField.WEBSITE -> KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
            // A number pad that has the minus sign and the point.
            OwnField.PHONE, OwnField.LATITUDE, OwnField.LONGITUDE, OwnField.PRECISION ->
                KeyboardOptions(keyboardType = KeyboardType.Phone)
            else -> KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
        },
        label = { Text(stringResource(field.label)) },
        supportingText = if (below.isEmpty()) null else ({ Text(below) }),
        modifier = Modifier.fillMaxWidth().testTag(tag))
}

@Composable
private fun DeleteQuestion(state: OwnListingState, actions: OwnListingActions) {
    val done = state.done != null
    AlertDialog(onDismissRequest = actions::close, modifier = Modifier.testTag("ownListing.deleteQuestion"),
        title = { Text(stringResource(R.string.own_listings_delete_title), Modifier.semantics { heading() }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.done?.let { Done(it) }
                if (state.busy) Text(stringResource(R.string.own_listings_deleting), Modifier.testTag("ownListing.busy"))
                state.notice?.let { Notice(it) }
                if (state.unconfirmed && !state.busy && !done) Text(
                    stringResource(R.string.own_listings_unconfirmed_delete), Modifier.testTag("ownListing.unconfirmed"))
            }
        },
        confirmButton = {
            if (done) TextButton(onClick = actions::close, modifier = Modifier.testTag("ownListing.close")) {
                Text(stringResource(R.string.own_listings_close))
            } else TextButton(onClick = actions::confirmDelete, enabled = !state.busy,
                modifier = Modifier.testTag("ownListing.confirmDelete")) {
                Text(stringResource(R.string.own_listings_delete))
            }
        },
        dismissButton = {
            if (!done) TextButton(onClick = actions::close, enabled = !state.sending,
                modifier = Modifier.testTag("ownListing.keep")) {
                Text(stringResource(R.string.own_listings_keep))
            }
        })
}

@Composable
private fun DiscardQuestion(state: OwnListingState, actions: OwnListingActions) {
    AlertDialog(onDismissRequest = actions::keepEditing, modifier = Modifier.testTag("ownListing.discardQuestion"),
        title = { Text(stringResource(R.string.own_listings_discard_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(when {
                    state.task == OwnTask.EDIT -> R.string.own_listings_discard_edit
                    state.unconfirmed -> R.string.own_listings_discard_unconfirmed
                    else -> R.string.own_listings_discard_add
                }))
            }
        },
        confirmButton = {
            TextButton(onClick = actions::discard, modifier = Modifier.testTag("ownListing.discard")) {
                Text(stringResource(R.string.own_listings_discard))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::keepEditing, modifier = Modifier.testTag("ownListing.keepEditing")) {
                Text(stringResource(R.string.own_listings_keep_editing))
            }
        })
}
