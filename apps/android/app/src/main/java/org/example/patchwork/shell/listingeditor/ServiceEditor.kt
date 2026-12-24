package org.example.patchwork.shell.listingeditor

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.AnswerKind
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.listing.Operator
import org.example.patchwork.shell.listing.PhoneApps
import org.example.patchwork.shell.listing.Question
import org.example.patchwork.shell.listing.ServiceDetails
import org.example.patchwork.shell.listing.ServiceProfileDecoder
import org.example.patchwork.shell.listing.dayLabels
import org.example.patchwork.shell.listing.questionLabels
import org.example.patchwork.shell.listing.serviceSections
import org.example.patchwork.shell.listing.valueLabels
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu
import org.json.JSONObject

private typealias Update = ((ServiceDraft) -> ServiceDraft) -> Unit

private val operatorLabels = mapOf(Operator.EQUALS to R.string.service_editor_equals,
    Operator.AT_MOST to R.string.service_editor_at_most, Operator.AT_LEAST to R.string.service_editor_at_least)

private val words = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
private val exact = KeyboardOptions(autoCorrectEnabled = false)
private val digits = KeyboardOptions(keyboardType = KeyboardType.Number)

private fun <T> List<T>.with(index: Int, item: T) = mapIndexed { at, old -> if (at == index) item else old }
private fun <T> List<T>.without(index: Int) = filterIndexed { at, _ -> at != index }
private fun List<ServiceProblem>.at(field: String) = firstOrNull { it.field == field }

/** The web's "Services at this location" form. One service is open at a time, the others are a few lines each. */
@Composable
internal fun ServiceEditor(state: ListingEditorState, original: ListingVersion, actions: ListingEditorActions) {
    HorizontalDivider()
    val heading = remember { FocusRequester() }
    Title(stringResource(R.string.services_heading), heading, "serviceEditor.heading", MaterialTheme.typography.titleLarge)
    val draft = state.services
    if (draft == null) {
        Text(stringResource(R.string.service_editor_uneditable), Modifier.testTag("serviceEditor.uneditable"))
        return
    }
    Text(stringResource(R.string.service_editor_source_notice), Modifier.testTag("serviceEditor.sourceNotice"))
    if (original.fromWebsite) Text(stringResource(R.string.service_editor_replaces_website),
        Modifier.testTag("serviceEditor.fromWebsite"))
    // Only which entry is open and which is asked about. The text itself stays in the view model.
    var open by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<String?>(null) }
    var removals by remember { mutableIntStateOf(0) }
    LaunchedEffect(removals) { if (removals > 0) heading.requestFocus() }
    val enabled = !state.busy
    val problems = state.serviceProblems
    Input(stringResource(R.string.service_editor_organization), draft.organization, "serviceEditor.organization",
        problems.firstOrNull { it.service == null }, enabled) { text -> actions.editServices { it.copy(organization = text) } }
    draft.services.forEach { service ->
        key(service.id) {
            HorizontalDivider()
            val own = problems.filter { it.service == service.id }
            if (open == service.id) ServiceForm(service, own, enabled, { change ->
                actions.editServices { now ->
                    now.copy(services = now.services.map { if (it.id == service.id) change(it) else it })
                }
            }, { open = null }, { removing = service.id })
            else ServiceRow(service, own.isNotEmpty()) { open = service.id }
        }
    }
    HorizontalDivider()
    if (draft.services.size < MAX_SERVICES) OutlinedButton(onClick = {
        val added = newService()
        actions.editServices { it.copy(services = it.services + added) }
        open = added.id
    }, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("serviceEditor.add")) {
        Text(stringResource(R.string.service_editor_add_service))
    }
    Preview(state, original)
    if (problems.isNotEmpty()) {
        Text(stringResource(R.string.service_editor_problems), Modifier.testTag("serviceEditor.problems"))
        problems.forEachIndexed { index, problem ->
            val name = draft.services.firstOrNull { it.id == problem.service }?.name
                ?.ifBlank { stringResource(R.string.service_editor_new_service) }
            val label = stringResource(problem.label)
            val entry = if (problem.number > 0) "$label ${problem.number}" else label
            val line = listOfNotNull(name, entry).joinToString(" · ") + ": " + problem.text()
            TextButton(onClick = { open = problem.service ?: open },
                modifier = Modifier.testTag("serviceEditor.problem.$index")) { Text(line) }
        }
    }
    draft.services.firstOrNull { it.id == removing }?.let { service ->
        val name = service.name.ifBlank { stringResource(R.string.service_editor_new_service) }
        AlertDialog(onDismissRequest = { removing = null }, modifier = Modifier.testTag("serviceEditor.confirm"),
            title = { Text(stringResource(R.string.service_editor_remove_title, name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.service_editor_remove_body))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    actions.editServices { now -> now.copy(services = now.services.filter { it.id != service.id }) }
                    removing = null
                    open = null
                    removals++
                }, modifier = Modifier.testTag("serviceEditor.confirm.remove")) {
                    Text(stringResource(R.string.service_editor_remove_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { removing = null }, modifier = Modifier.testTag("serviceEditor.confirm.keep")) {
                    Text(stringResource(R.string.listing_editor_keep_editing))
                }
            })
    }
}

/** A heading that can take focus, which is where focus goes when the entry that had it is removed. */
@Composable
private fun Title(text: String, focus: FocusRequester, tag: String, style: TextStyle) {
    Text(text, Modifier.focusRequester(focus).focusable().semantics { heading() }.testTag(tag), style = style)
}

@Composable
private fun ServiceProblem.text() = if (limit > 0) stringResource(message, limit) else stringResource(message)

@Composable
private fun Input(label: String, value: String, tag: String, problem: ServiceProblem?, enabled: Boolean,
    help: String? = null, lines: Int = 1, keyboard: KeyboardOptions = words, change: (String) -> Unit) {
    val under = problem?.text() ?: help
    // No rememberSaveable: unsaved text stays in the view model.
    OutlinedTextField(value, change, enabled = enabled, isError = problem != null, singleLine = lines == 1,
        minLines = lines, keyboardOptions = keyboard, label = { Text(label) },
        supportingText = under?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth().testTag(tag))
}

@Composable
private fun Action(text: String, tag: String, enabled: Boolean, press: () -> Unit) {
    TextButton(onClick = press, enabled = enabled, modifier = Modifier.testTag(tag)) { Text(text) }
}

@Composable
private fun ServiceRow(service: ServiceDraft, attention: Boolean, open: () -> Unit) {
    val tag = "serviceEditor.${service.id}"
    val name = service.name.ifBlank { stringResource(R.string.service_editor_new_service) }
    Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    if (service.opaque) {
        Text(stringResource(R.string.service_editor_kept), Modifier.testTag("$tag.kept"))
        return
    }
    val filled = mutableListOf<String>()
    if (service.hours != null || service.hoursLocked) filled += stringResource(R.string.service_editor_hours)
    ServiceField.entries.filter { !service.values[it].isNullOrBlank() || it in service.locked }
        .forEach { filled += stringResource(it.label) }
    if (service.rules.isNotEmpty() || service.rulesLocked) filled += stringResource(R.string.service_editor_requirements)
    Text(if (filled.isEmpty()) stringResource(R.string.service_editor_nothing) else filled.joinToString(", "),
        Modifier.testTag("$tag.summary"))
    if (service.reconfirm) Text(stringResource(R.string.service_editor_will_confirm))
    if (attention) Text(stringResource(R.string.service_editor_attention), color = MaterialTheme.colorScheme.error)
    OutlinedButton(onClick = open, modifier = Modifier.fillMaxWidth().testTag("$tag.open")) {
        Text(stringResource(R.string.service_editor_edit, name))
    }
}

@Composable
private fun ServiceForm(service: ServiceDraft, problems: List<ServiceProblem>, enabled: Boolean, update: Update,
    close: () -> Unit, remove: () -> Unit) {
    val tag = "serviceEditor.${service.id}"
    val name = service.name.ifBlank { stringResource(R.string.service_editor_new_service) }
    Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Input(stringResource(R.string.service_editor_name), service.name, "$tag.name", problems.at("name"), enabled) { text ->
        update { it.copy(name = text) }
    }
    // A new service is confirmed by saving it, so there is nothing to confirm again.
    if (!service.isNew) {
        if (service.partlyUnread) Text(stringResource(R.string.service_editor_no_reconfirm),
            Modifier.testTag("$tag.noReconfirm"))
        else CheckRow(stringResource(R.string.service_editor_reconfirm), service.reconfirm, "$tag.reconfirm", enabled) {
                checked -> update { it.copy(reconfirm = checked) }
        }
    }
    ServiceField.entries.forEach { FieldInput(service, it, problems.at(it.wire), enabled, update) }
    HoursForm(service, problems, enabled, update)
    RulesForm(service, problems, enabled, update)
    OutlinedButton(onClick = close, modifier = Modifier.fillMaxWidth().testTag("$tag.close")) {
        Text(stringResource(R.string.service_editor_close, name))
    }
    Action(stringResource(R.string.service_editor_remove, name), "$tag.remove", enabled, remove)
}

@Composable
private fun FieldInput(service: ServiceDraft, field: ServiceField, problem: ServiceProblem?, enabled: Boolean,
    update: Update) {
    val tag = "serviceEditor.${service.id}.${field.wire}"
    val label = stringResource(field.label)
    if (field in service.locked) {
        Text(stringResource(R.string.services_field, label, stringResource(R.string.service_editor_kept)),
            Modifier.testTag("$tag.kept"))
        return
    }
    val value = service.values[field].orEmpty()
    fun change(text: String) = update {
        it.copy(values = if (text.isEmpty()) it.values - field else it.values + (field to text))
    }
    if (field.kind == PartKind.CHOICE) {
        Text(label)
        ChoiceMenu(value, listOf("") + field.choices, {
            stringResource(valueLabels[it] ?: R.string.service_editor_unknown)
        }, enabled, tag, label, ::change)
        return
    }
    Input(label, value, tag, problem, enabled,
        help = if (field.kind == PartKind.LIST) stringResource(R.string.service_editor_lines) else null,
        lines = if (field.kind == PartKind.LINK) 1 else 2,
        keyboard = if (field.kind == PartKind.LINK) KeyboardOptions(keyboardType = KeyboardType.Uri,
            autoCorrectEnabled = false) else words, change = ::change)
}

/** Opening and closing times of the entry called [entry], which both labels name. */
@Composable
private fun IntervalInputs(entry: String, hours: IntervalDraft, tag: String, field: String,
    problems: List<ServiceProblem>, enabled: Boolean, change: (IntervalDraft) -> Unit) {
    Input(stringResource(R.string.service_editor_opens, entry), hours.start, "$tag.start", problems.at("$field.start"),
        enabled, keyboard = digits) { change(hours.copy(start = it)) }
    Input(stringResource(R.string.service_editor_closes, entry), hours.end, "$tag.end", problems.at("$field.end"),
        enabled, keyboard = digits) { change(hours.copy(end = it)) }
}

@Composable
private fun HoursForm(service: ServiceDraft, problems: List<ServiceProblem>, enabled: Boolean, update: Update) {
    val tag = "serviceEditor.${service.id}"
    val title = remember { FocusRequester() }
    val weeklyTitle = remember { FocusRequester() }
    val datesTitle = remember { FocusRequester() }
    Title(stringResource(R.string.service_editor_hours), title, "$tag.hours.title", MaterialTheme.typography.titleSmall)
    if (service.hoursLocked) {
        Text(stringResource(R.string.service_editor_kept), Modifier.testTag("$tag.hours.kept"))
        return
    }
    val hours = service.hours
    if (hours == null) {
        OutlinedButton(onClick = { update { it.copy(hours = HoursDraft()) } }, enabled = enabled,
            modifier = Modifier.testTag("$tag.hours.add")) { Text(stringResource(R.string.service_editor_add_hours)) }
        return
    }
    fun change(edit: (HoursDraft) -> HoursDraft) = update { it.copy(hours = it.hours?.let(edit)) }
    Input(stringResource(R.string.service_editor_timezone), hours.zone, "$tag.hours.zone", problems.at("hours.zone"),
        enabled, help = stringResource(R.string.service_editor_timezone_help), keyboard = exact) { text ->
        change { it.copy(zone = text) }
    }

    Title(stringResource(R.string.service_editor_weekly), weeklyTitle, "$tag.weekly.title",
        MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.service_editor_time_help))
    Text(stringResource(R.string.service_editor_overnight))
    hours.weekly.forEachIndexed { index, weekly ->
        val entry = "$tag.weekly.$index"
        val day = stringResource(dayLabels[weekly.day])
        fun set(next: WeeklyDraft) = change { it.copy(weekly = it.weekly.with(index, next)) }
        Text(stringResource(R.string.service_editor_day))
        ChoiceMenu(weekly.day, dayLabels.indices.toList(), { stringResource(dayLabels[it]) }, enabled, "$entry.day") {
            set(weekly.copy(day = it))
        }
        IntervalInputs(day, weekly.hours, entry, "weekly.$index", problems, enabled) { set(weekly.copy(hours = it)) }
        val start = minutes(weekly.hours.start)
        val end = closingMinutes(weekly.hours.end)
        if (start != null && end != null && end < start) Text(stringResource(R.string.services_next_day),
            Modifier.testTag("$entry.nextDay"))
        Action(stringResource(R.string.service_editor_remove_weekly, day, weekly.hours.start, weekly.hours.end),
            "$entry.remove", enabled) {
            change { it.copy(weekly = it.weekly.without(index)) }
            weeklyTitle.requestFocus()
        }
    }
    if (hours.weekly.size < MAX_WEEKLY) Action(stringResource(R.string.service_editor_add_weekly), "$tag.weekly.add",
        enabled) { change { it.copy(weekly = it.weekly + newWeekly) } }

    Title(stringResource(R.string.service_editor_dates), datesTitle, "$tag.date.title",
        MaterialTheme.typography.titleSmall)
    hours.dates.forEachIndexed { index, date ->
        val entry = "$tag.date.$index"
        val name = date.date.ifBlank { stringResource(R.string.service_editor_date_number, index + 1) }
        val closed = date.intervals.isEmpty()
        fun set(next: DateDraft) = change { it.copy(dates = it.dates.with(index, next)) }
        Input(stringResource(if (closed) R.string.service_editor_closed_on else R.string.service_editor_special_on),
            date.date, "$entry.date", problems.at("date.$index.date"), enabled,
            help = stringResource(R.string.service_editor_date_help), keyboard = digits) { set(date.copy(date = it)) }
        date.intervals.forEachIndexed { at, interval ->
            IntervalInputs(stringResource(R.string.service_editor_opening, at + 1, name), interval, "$entry.$at",
                "date.$index.$at", problems, enabled) { set(date.copy(intervals = date.intervals.with(at, it))) }
            Action(stringResource(R.string.service_editor_remove_opening, at + 1, name), "$entry.$at.remove", enabled) {
                set(date.copy(intervals = date.intervals.without(at)))
                datesTitle.requestFocus()
            }
        }
        if (date.intervals.size < MAX_INTERVALS) Action(stringResource(R.string.service_editor_add_opening, name),
            "$entry.add", enabled) { set(date.copy(intervals = date.intervals + IntervalDraft())) }
        Action(stringResource(if (closed) R.string.service_editor_remove_closure
            else R.string.service_editor_remove_special, name), "$entry.remove", enabled) {
            change { it.copy(dates = it.dates.without(index)) }
            datesTitle.requestFocus()
        }
    }
    if (hours.dates.size < MAX_DATES) Action(stringResource(R.string.service_editor_add_closure), "$tag.date.add",
        enabled) { change { it.copy(dates = it.dates + DateDraft()) } }
    Action(stringResource(R.string.service_editor_clear_hours), "$tag.hours.clear", enabled) {
        update { it.copy(hours = null) }
        title.requestFocus()
    }
}

@Composable
private fun RulesForm(service: ServiceDraft, problems: List<ServiceProblem>, enabled: Boolean, update: Update) {
    val tag = "serviceEditor.${service.id}"
    val title = remember { FocusRequester() }
    Title(stringResource(R.string.service_editor_requirements), title, "$tag.rules.title",
        MaterialTheme.typography.titleSmall)
    if (service.rulesLocked) {
        Text(stringResource(R.string.service_editor_kept), Modifier.testTag("$tag.rules.kept"))
        return
    }
    Text(stringResource(R.string.service_editor_rules_help))
    service.rules.forEachIndexed { index, rule ->
        val entry = "$tag.rule.$index"
        val number = index + 1
        val draft = rule.draft
        if (draft == null) {
            val said = remember(rule.raw) { JSONObject("{\"rule\":${rule.raw}}").optJSONObject("rule")
                ?.optString("description").orEmpty() }
            Text(listOf(stringResource(R.string.service_editor_requirement_number, number), said,
                stringResource(R.string.service_editor_kept)).filter { it.isNotEmpty() }.joinToString(" · "),
                Modifier.testTag("$entry.kept"))
            return@forEachIndexed
        }
        fun set(next: RuleDraft) = update { it.copy(rules = it.rules.with(index, rule.copy(draft = next))) }
        Text(stringResource(R.string.service_editor_question, number))
        ChoiceMenu(draft.question, Question.entries, { stringResource(questionLabels.getValue(it)) }, enabled,
            "$entry.question") { if (it != draft.question) set(draft.about(it)) }
        if (draft.question.kind == AnswerKind.NUMBER) {
            val operator = stringResource(R.string.service_editor_operator, number)
            Text(operator)
            ChoiceMenu(draft.operator, Operator.entries, { stringResource(operatorLabels.getValue(it)) }, enabled,
                "$entry.operator", operator) { set(draft.copy(operator = it)) }
        }
        val value = stringResource(R.string.service_editor_value, number)
        if (draft.question.kind == AnswerKind.YES_NO) {
            Text(value)
            ChoiceMenu(draft.value, listOf("true", "false"), {
                stringResource(if (it == "true") R.string.services_yes else R.string.services_no)
            }, enabled, "$entry.value", value) { set(draft.copy(value = it)) }
        } else {
            Input(value, draft.value, "$entry.value", problems.at("rule.$index.value"), enabled,
                keyboard = if (draft.question.kind == AnswerKind.STATE) KeyboardOptions(autoCorrectEnabled = false,
                    capitalization = KeyboardCapitalization.Characters) else
                    KeyboardOptions(keyboardType = KeyboardType.Decimal)) { set(draft.copy(value = it)) }
        }
        Input(stringResource(R.string.service_editor_description, number), draft.description, "$entry.description",
            problems.at("rule.$index.description"), enabled, lines = 2) { set(draft.copy(description = it)) }
        Action(if (draft.description.isBlank()) stringResource(R.string.service_editor_remove_rule, number)
            else stringResource(R.string.service_editor_remove_named_rule, number, draft.description),
            "$entry.remove", enabled) {
            update { it.copy(rules = it.rules.without(index)) }
            title.requestFocus()
        }
    }
    if (service.rules.size < MAX_RULES) Action(stringResource(R.string.service_editor_add_rule), "$tag.rules.add",
        enabled) { update { it.copy(rules = it.rules + newRule) } }
}

/**
 * The public page's own rendering of what would be published, with each detail dated as the server would date it
 * if it were saved now.
 */
@Composable
private fun Preview(state: ListingEditorState, original: ListingVersion) {
    var shown by remember { mutableStateOf(false) }
    val visibility = stringResource(if (shown) R.string.services_check_shown else R.string.services_check_hidden)
    OutlinedButton(onClick = { shown = !shown }, modifier = Modifier.fillMaxWidth()
        .testTag("serviceEditor.preview.toggle").semantics { stateDescription = visibility }) {
        Text(stringResource(R.string.service_editor_preview))
    }
    val draft = state.services
    val uri = state.uri
    if (!shown || draft == null || uri == null) return
    val context = LocalContext.current
    val phone = remember(context) { PhoneApps(context) }
    Column(Modifier.fillMaxWidth().testTag("serviceEditor.preview"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.serviceProblems.isNotEmpty()) {
            Text(stringResource(R.string.service_editor_preview_fix))
            return@Column
        }
        val now = remember(draft) { Instant.now() }
        val profile = remember(draft, original) {
            val json = if (!state.servicesChanged) original.profile?.let { JSONObject(it) } else confirmedProfile(
                draft.json(original.profile, original.source(state.draft[ListingField.WEBSITE].orEmpty())),
                original.profile, draft.services.filter { it.reconfirm }.map { it.id }.toSet(), now)
            json?.let { ServiceProfileDecoder.decode(JSONObject().put("serviceProfile", it)) }
        }
        when {
            profile == null && original.fromWebsite -> Text(stringResource(R.string.service_editor_preview_website))
            profile == null || (profile.services.isEmpty() && !profile.unreadable) ->
                Text(stringResource(R.string.service_editor_preview_none))
            else -> {
                if (state.servicesChanged) Text(stringResource(R.string.service_editor_preview_note))
                ServiceDetails(uri, profile, serviceSections(profile, now), now) { link, _ ->
                    phone.perform(ListingAction.Open(link))
                }
            }
        }
    }
}

/** A service as typed, in lines, so two versions of it can be read side by side. */
@Composable
private fun said(service: ServiceDraft?): String {
    if (service == null) return stringResource(R.string.service_editor_removed)
    val lines = mutableListOf(service.name)
    ServiceField.entries.forEach { field ->
        val value = service.values[field]?.takeIf { it.isNotBlank() } ?: return@forEach
        val text = if (field.kind == PartKind.CHOICE) stringResource(valueLabels[value] ?: R.string.services_unknown)
            else value.replace("\n", ", ")
        lines += stringResource(R.string.services_field, stringResource(field.label), text)
    }
    service.hours?.let { hours ->
        lines += stringResource(R.string.services_hours, hours.zone)
        hours.weekly.forEach {
            lines += stringResource(R.string.services_field, stringResource(dayLabels[it.day]),
                "${it.hours.start}–${it.hours.end}")
        }
        hours.dates.forEach { date ->
            lines += if (date.intervals.isEmpty()) stringResource(R.string.services_closed_on, date.date)
                else stringResource(R.string.services_special_hours, date.date,
                    date.intervals.joinToString { "${it.start}–${it.end}" })
        }
    }
    service.rules.forEachIndexed { index, rule ->
        val draft = rule.draft ?: return@forEachIndexed
        val value = if (draft.question.kind != AnswerKind.YES_NO) draft.value
            else stringResource(if (draft.value == "true") R.string.services_yes else R.string.services_no)
        lines += stringResource(R.string.services_field,
            stringResource(R.string.service_editor_requirement_number, index + 1),
            "${draft.description} (${stringResource(questionLabels.getValue(draft.question))} · " +
                "${stringResource(operatorLabels.getValue(draft.operator))} $value)")
    }
    if (service.reconfirm) lines += stringResource(R.string.service_editor_will_confirm)
    if (service.partlyUnread) lines += stringResource(R.string.services_incomplete)
    return lines.joinToString("\n")
}

@Composable
private fun Pick(text: String, selected: Boolean, tag: String, enabled: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = choose).padding(vertical = 8.dp)) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Text(text, Modifier.padding(start = 8.dp))
    }
}

/** After a conflict: both versions of each service both sides changed, and which one to keep. */
@Composable
internal fun ServiceConflict(state: ListingEditorState, original: ListingVersion, published: ListingVersion,
    actions: ListingEditorActions) {
    if (!state.servicesChanged) {
        if (published.services != original.services) Text(stringResource(R.string.service_editor_conflict_theirs),
            Modifier.testTag("serviceEditor.conflict.theirs"))
        return
    }
    val rebased = state.rebased
    if (rebased == null) {
        Text(stringResource(R.string.service_editor_conflict_unreadable),
            Modifier.testTag("serviceEditor.conflict.unreadable"))
        return
    }
    Text(stringResource(R.string.service_editor_conflict_services), Modifier.testTag("serviceEditor.conflict.services"))
    // The organization name belongs to no service. A changed one stays, and the published one is shown beside it.
    val mine = state.services?.organization.orEmpty()
    val theirs = published.services?.organization.orEmpty()
    if (mine != original.services?.organization.orEmpty() && mine != theirs) {
        val nothing = stringResource(R.string.listing_editor_nothing)
        Column(Modifier.testTag("serviceEditor.differs.organization")) {
            Text(stringResource(R.string.service_editor_organization), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.listing_editor_published_now, theirs.ifEmpty { nothing }))
            Text(stringResource(R.string.listing_editor_on_form, mine.ifEmpty { nothing }))
        }
    }
    rebased.clashes.forEach { clash ->
        val tag = "serviceEditor.clash.${clash.id}"
        val name = (clash.mine ?: clash.theirs)?.name.orEmpty()
            .ifBlank { stringResource(R.string.service_editor_new_service) }
        Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.listing_editor_published_now, said(clash.theirs)), Modifier.testTag("$tag.published"))
        Text(stringResource(R.string.listing_editor_on_form, said(clash.mine)), Modifier.testTag("$tag.form"))
        Column(Modifier.fillMaxWidth()) {
            Pick(stringResource(R.string.service_editor_use_published, name), state.choices[clash.id] == false,
                "$tag.usePublished", !state.busy) { actions.choose(clash.id, false) }
            Pick(stringResource(R.string.service_editor_keep_mine, name), state.choices[clash.id] == true,
                "$tag.keepMine", !state.busy) { actions.choose(clash.id, true) }
        }
    }
    if (rebased.clashes.isNotEmpty()) Text(stringResource(R.string.service_editor_clash_help))
}
