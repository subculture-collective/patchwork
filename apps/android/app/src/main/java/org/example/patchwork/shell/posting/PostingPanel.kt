package org.example.patchwork.shell.posting

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDateTime
import java.time.ZoneId
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.displayTime

val postingScreen = MemberScreen("posting", R.string.posting_title) { member ->
    val context = LocalContext.current
    val app = context.applicationContext
    val model: PostingViewModel = viewModel { PostingViewModel(member.did, postDrafts(app), { bundledGeography(app.assets) }) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { model.save() }
    PostingPanel(model.state, model::edit, { model.check() }, model::delete) { current, picked ->
        pickTime(context, current, picked)
    }
}

/** The phone's own date and time pickers. */
private fun pickTime(context: Context, current: String, picked: (String) -> Unit) {
    val start = if (current.isEmpty()) LocalDateTime.now() else LocalDateTime.parse(current)
    DatePickerDialog(context, { _, year, month, day ->
        TimePickerDialog(context, { _, hour, minute ->
            picked(LocalDateTime.of(year, month + 1, day, hour, minute).toString())
        }, start.hour, start.minute, DateFormat.is24HourFormat(context)).show()
    }, start.year, start.monthValue - 1, start.dayOfMonth).show()
}

private val categoryLabels = mapOf(
    AidCategory.FOOD to R.string.category_food, AidCategory.SHELTER to R.string.category_shelter,
    AidCategory.MEDICAL to R.string.category_medical, AidCategory.TRANSPORT to R.string.category_transport,
    AidCategory.CHILDCARE to R.string.category_childcare, AidCategory.OTHER to R.string.category_other)

private val issueLabels = mapOf(
    PostingIssue.TITLE to R.string.posting_issue_title, PostingIssue.DESCRIPTION to R.string.posting_issue_description,
    PostingIssue.LOCATION to R.string.posting_issue_location, PostingIssue.UNSUPPORTED_ZIP to R.string.posting_issue_zip,
    PostingIssue.TIME_ORDER to R.string.posting_issue_time)

/** Cuts typed or pasted text at [max] without splitting a character in two. */
private fun String.limit(max: Int) = if (length <= max) this else
    take(if (this[max - 1].isHighSurrogate()) max - 1 else max)

/** The composer. Publishing (#267) belongs below the check button, using [PostingDraft.check]. */
@Composable
fun PostingPanel(state: PostingState, edit: (PostingDraft) -> Unit, check: () -> Unit, delete: () -> Unit,
    pickTime: (current: String, picked: (String) -> Unit) -> Unit) {
    if (state.loading) {
        Text(stringResource(R.string.posting_loading), Modifier.testTag("posting.loading"))
        return
    }
    val draft = state.draft
    Text(stringResource(R.string.posting_unavailable), Modifier.testTag("posting.unavailable"))
    Text(stringResource(R.string.posting_draft_kept), Modifier.testTag("posting.kept"), style = MaterialTheme.typography.bodySmall)
    if (state.restored) Notice(R.string.posting_restored, "posting.restored")
    if (state.saveFailed) Notice(R.string.posting_save_failed, "posting.saveFailed")

    Text(stringResource(R.string.posting_type), style = MaterialTheme.typography.titleMedium)
    Column(Modifier.selectableGroup()) {
        listOf(false to R.string.posting_type_request, true to R.string.posting_type_offer).forEach { (offer, label) ->
            Row(Modifier.fillMaxWidth().testTag(if (offer) "posting.offer" else "posting.request")
                .selectable(selected = draft.offer == offer, role = Role.RadioButton) { edit(draft.copy(offer = offer)) }
                .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = draft.offer == offer, onClick = null)
                Text(stringResource(label), Modifier.padding(start = 8.dp))
            }
        }
    }
    Text(stringResource(if (draft.offer) R.string.posting_offer_heading else R.string.posting_request_heading),
        Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(if (draft.offer) R.string.posting_offer_about else R.string.posting_request_about))

    OutlinedTextField(draft.postalCode, { edit(draft.copy(postalCode = it.limit(POSTAL_CODE_MAX), countyInstead = false)) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        label = { Text(stringResource(if (draft.offer) R.string.posting_offer_zip else R.string.posting_request_zip)) },
        supportingText = { Text(stringResource(if (draft.offer) R.string.posting_offer_zip_help else R.string.posting_request_zip_help)) },
        modifier = Modifier.fillMaxWidth().testTag("posting.zip"))
    state.area?.takeIf { it.small }?.let { area ->
        Notice(R.string.posting_small_zip, "posting.smallZip")
        CheckRow(stringResource(R.string.posting_show_county, area.county, area.state), draft.countyInstead,
            "posting.county") { edit(draft.copy(countyInstead = it)) }
        Text(stringResource(R.string.posting_previous_publication), style = MaterialTheme.typography.bodySmall)
    }

    val sentences = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
    OutlinedTextField(draft.title, { edit(draft.copy(title = it.limit(TITLE_MAX))) }, keyboardOptions = sentences,
        label = { Text(stringResource(R.string.posting_field_title)) }, modifier = Modifier.fillMaxWidth().testTag("posting.field.title"))
    OutlinedTextField(draft.description, { edit(draft.copy(description = it.limit(DESCRIPTION_MAX))) }, minLines = 4,
        keyboardOptions = sentences, label = { Text(stringResource(R.string.posting_field_description)) },
        modifier = Modifier.fillMaxWidth().testTag("posting.field.description"))

    Text(stringResource(R.string.posting_category))
    ChoiceMenu(draft.category, AidCategory.entries, { stringResource(categoryLabels.getValue(it)) }, true,
        "posting.category") { edit(draft.copy(category = it)) }
    if (!draft.offer) {
        Text(stringResource(R.string.posting_urgency))
        ChoiceMenu(draft.urgency, (1..5).toList(), { it.toString() }, true, "posting.urgency") { edit(draft.copy(urgency = it)) }
        Text(stringResource(R.string.posting_urgency_hint), style = MaterialTheme.typography.bodySmall)
    }
    OutlinedTextField(draft.tagsText, { edit(draft.copy(tagsText = it.limit(TAGS_MAX))) },
        label = { Text(stringResource(R.string.posting_tags)) }, modifier = Modifier.fillMaxWidth().testTag("posting.tags"))

    TimeField(R.string.posting_start, draft.startAt, "posting.start", pickTime) { edit(draft.copy(startAt = it)) }
    TimeField(R.string.posting_end, draft.endAt, "posting.end", pickTime) { edit(draft.copy(endAt = it)) }
    Text(stringResource(R.string.posting_time_help), style = MaterialTheme.typography.bodySmall)

    Text(stringResource(R.string.posting_before_publishing), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(if (draft.offer) R.string.posting_offer_public else R.string.posting_request_public))
    Text(stringResource(R.string.posting_never_public))

    state.issues?.let { issues ->
        Column(Modifier.testTag("posting.result").semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            if (issues.isEmpty()) Text(stringResource(R.string.posting_nothing_missing))
            else Text(stringResource(R.string.posting_fix))
            issues.forEach { Text(stringResource(issueLabels.getValue(it)), color = MaterialTheme.colorScheme.error) }
        }
    }
    Button(onClick = check, modifier = Modifier.testTag("posting.check")) { Text(stringResource(R.string.posting_check)) }
    OutlinedButton(onClick = delete, enabled = draft != PostingDraft(), modifier = Modifier.testTag("posting.delete")) {
        Text(stringResource(R.string.posting_delete))
    }
}

@Composable
private fun Notice(text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun TimeField(label: Int, value: String, tag: String,
    pickTime: (String, (String) -> Unit) -> Unit, change: (String) -> Unit) {
    Text(stringResource(label))
    OutlinedButton(onClick = { pickTime(value, change) }, modifier = Modifier.testTag(tag)) {
        Text(if (value.isEmpty()) stringResource(R.string.posting_time_unset)
            else displayTime(LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant().toString()))
    }
    if (value.isNotEmpty()) TextButton(onClick = { change("") }, modifier = Modifier.testTag("$tag.clear")) {
        Text(stringResource(R.string.posting_time_clear))
    }
}
