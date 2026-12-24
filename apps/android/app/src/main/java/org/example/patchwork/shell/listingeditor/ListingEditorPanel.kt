package org.example.patchwork.shell.listingeditor

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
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
import org.example.patchwork.shell.member.Member

/** The signed-in member's editor. Kept with the member, so signing out clears it. */
@Composable
fun listingEditor(member: Member): ListingEditorViewModel = viewModel(viewModelStoreOwner = member) {
    ListingEditorViewModel(ListingEditorApi(member.api))
}

/**
 * Put once above the tabs. The editor then stays put while the page that opened it reloads or the
 * session is checked again, and the only ways out of it are its own, which ask about unsaved text.
 */
@Composable
fun ListingEditorHost() {
    val member = viewModel<AuthViewModel>().member ?: return
    val model = listingEditor(member)
    ListingEditorDialog(model.state, model)
}

/** The editor over the whole screen. The back button goes through [ListingEditorActions.close]. */
@Composable
fun ListingEditorDialog(state: ListingEditorState, actions: ListingEditorActions) {
    if (state.uri == null) return
    Dialog(onDismissRequest = actions::close, properties = DialogProperties(dismissOnClickOutside = false)) {
        // Stretched as a window, so the form is measured by the room the window has. Turning the platform's
        // width off instead measures it by the whole screen, which puts the last buttons below the screen.
        val window = (LocalView.current.parent as DialogWindowProvider).window
        SideEffect { window.setLayout(MATCH_PARENT, MATCH_PARENT) }
        Surface(Modifier.fillMaxSize()) {
            ListingEditorPanel(state, actions, Modifier.verticalScroll(rememberScrollState()).padding(24.dp))
        }
    }
}

@Composable
fun ListingEditorPanel(state: ListingEditorState, actions: ListingEditorActions, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.listing_editor_edit), Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall)
        state.loadFailure?.let {
            Text(stringResource(it), Modifier.testTag("listingEditor.error"))
            Button(onClick = actions::retry, enabled = !state.busy, modifier = Modifier.testTag("listingEditor.retry")) {
                Text(stringResource(R.string.listing_editor_retry))
            }
        }
        if (state.original != null) {
            ListingField.entries.forEach { Field(it, state.draft[it].orEmpty(), !state.busy, actions) }
            Text(stringResource(R.string.listing_editor_address), Modifier.testTag("listingEditor.address"))
            ServiceEditor(state, state.original, actions)
            if (state.conflict) Conflict(state, state.original, actions)
        }
        // Next to the buttons, where the person is looking when a save is answered.
        if (state.busy) Text(stringResource(
            if (state.original == null || state.conflict) R.string.listing_editor_loading
            else R.string.listing_editor_saving), Modifier.testTag("listingEditor.busy"))
        state.notice?.let {
            Text(stringResource(it), Modifier.testTag("listingEditor.notice")
                .semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (state.original != null) Button(onClick = actions::save, enabled = state.canSave,
            modifier = Modifier.fillMaxWidth().testTag("listingEditor.save")) {
            Text(stringResource(R.string.listing_editor_save))
        }
        OutlinedButton(onClick = actions::close, enabled = !state.busy || state.original == null,
            modifier = Modifier.fillMaxWidth().testTag("listingEditor.close")) {
            Text(stringResource(if (state.dirty) R.string.listing_editor_cancel else R.string.listing_editor_close))
        }
    }
    state.asking?.let { Question(it, actions) }
}

@Composable
private fun Field(field: ListingField, value: String, enabled: Boolean, actions: ListingEditorActions) {
    val problem = field.problem(value)
    val short = field == ListingField.NAME || field == ListingField.WEBSITE || field == ListingField.PHONE
    // No rememberSaveable: unsaved text stays in the view model.
    OutlinedTextField(value, { actions.edit(field, it) }, enabled = enabled, isError = problem != null,
        singleLine = short, minLines = if (short) 1 else 2,
        keyboardOptions = when (field) {
            ListingField.WEBSITE -> KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
            ListingField.PHONE -> KeyboardOptions(keyboardType = KeyboardType.Phone)
            else -> KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
        },
        label = { Text(stringResource(field.label)) },
        supportingText = {
            Text(when (problem) {
                ListingProblem.MISSING -> stringResource(R.string.listing_editor_missing)
                ListingProblem.TOO_LONG -> stringResource(R.string.listing_editor_too_long, field.limit ?: 0)
                ListingProblem.NOT_A_LINK -> stringResource(R.string.listing_editor_not_a_link)
                null -> when {
                    field.limit == null -> stringResource(R.string.listing_editor_website_help)
                    field.required -> stringResource(R.string.listing_editor_required, field.limit)
                    else -> stringResource(R.string.listing_editor_optional, field.limit)
                }
            })
        },
        modifier = Modifier.fillMaxWidth().testTag("listingEditor.${field.name.lowercase()}"))
}

/** Both versions of every field that differs, and the two ways on. Nothing is sent from here. */
@Composable
private fun Conflict(state: ListingEditorState, original: ListingVersion, actions: ListingEditorActions) {
    val idle = !state.busy
    Column(Modifier.fillMaxWidth().testTag("listingEditor.conflict"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.listing_editor_conflict), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium)
        val published = state.published
        if (published == null) {
            OutlinedButton(onClick = actions::compare, enabled = idle,
                modifier = Modifier.testTag("listingEditor.compare")) {
                Text(stringResource(R.string.listing_editor_compare))
            }
            return@Column
        }
        if (published.details == original.details && published.services == original.services) {
            Text(stringResource(R.string.listing_editor_conflict_other), Modifier.testTag("listingEditor.unchanged"))
        }
        val nothing = stringResource(R.string.listing_editor_nothing)
        ListingField.entries.filter { state.draft[it] != published.details[it] }.forEach { field ->
            Column(Modifier.testTag("listingEditor.differs.${field.name.lowercase()}")) {
                Text(stringResource(field.label), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.listing_editor_published_now,
                    published.details[field].orEmpty().ifEmpty { nothing }))
                Text(stringResource(R.string.listing_editor_on_form, state.draft[field].orEmpty().ifEmpty { nothing }))
            }
        }
        ServiceConflict(state, original, published, actions)
        Text(stringResource(R.string.listing_editor_keep_help))
        Button(onClick = actions::keepChanges, enabled = state.canKeep,
            modifier = Modifier.fillMaxWidth().testTag("listingEditor.keep")) {
            Text(stringResource(R.string.listing_editor_keep))
        }
        OutlinedButton(onClick = actions::reload, enabled = idle,
            modifier = Modifier.fillMaxWidth().testTag("listingEditor.reload")) {
            Text(stringResource(R.string.listing_editor_reload))
        }
    }
}

@Composable
private fun Question(asking: Discard, actions: ListingEditorActions) {
    AlertDialog(onDismissRequest = actions::keepEditing, modifier = Modifier.testTag("listingEditor.confirm"),
        title = { Text(stringResource(R.string.listing_editor_discard_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(if (asking == Discard.CLOSE) R.string.listing_editor_discard_close
                    else R.string.listing_editor_discard_reload))
            }
        },
        confirmButton = {
            TextButton(onClick = actions::discard, modifier = Modifier.testTag("listingEditor.confirm.discard")) {
                Text(stringResource(R.string.listing_editor_discard))
            }
        },
        dismissButton = {
            TextButton(onClick = actions::keepEditing, modifier = Modifier.testTag("listingEditor.confirm.keep")) {
                Text(stringResource(R.string.listing_editor_keep_editing))
            }
        })
}
