package org.example.patchwork.shell.profile

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu

private val availabilityLabels = mapOf(
    "immediate" to R.string.volunteer_availability_immediate,
    "within-24h" to R.string.volunteer_availability_within_24h,
    "scheduled" to R.string.volunteer_availability_scheduled,
    "unavailable" to R.string.volunteer_availability_unavailable)
private val capabilityLabels = mapOf(
    "transport" to R.string.volunteer_capability_transport,
    "food-delivery" to R.string.volunteer_capability_food_delivery,
    "translation" to R.string.volunteer_capability_translation,
    "first-aid" to R.string.volunteer_capability_first_aid,
    "childcare" to R.string.volunteer_capability_childcare,
    "other" to R.string.volunteer_capability_other)

/** A value this app does not know is shown as such, never as one it does. */
@Composable
internal fun knownLabel(value: String, labels: Map<String, Int>): String =
    labels[value]?.let { stringResource(it) } ?: stringResource(R.string.volunteer_value_unknown, value)

@StringRes
private fun failureText(code: String): Int = when (code) {
    "SUBMISSION_REVIEW_REQUIRED", "CONTENT_REVIEW_REQUIRED", "SENSITIVE_DATA_REVIEW" -> R.string.volunteer_held
    "EMERGENCY_INTENT_REVIEW" -> R.string.volunteer_emergency
    "US_LOCATION_REQUIRED" -> R.string.volunteer_us_only
    "SUBMISSION_TOO_LONG" -> R.string.volunteer_too_long
    "SUBMISSION_SAFETY_UNAVAILABLE" -> R.string.volunteer_safety_unavailable
    "INVALID_COMMAND" -> R.string.volunteer_rejected
    else -> memberFailureText(code)
}

@Composable
internal fun Status(@StringRes text: Int, tag: String, error: Boolean = false) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Field(value: String, @StringRes label: Int, tag: String, enabled: Boolean, error: Int? = null,
    hint: Int? = null, help: Int? = null, lines: Int = 1, keyboard: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit) {
    val below = error ?: help
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth().testTag(tag), enabled = enabled,
        label = { Text(stringResource(label)) }, placeholder = hint?.let { { Text(stringResource(it)) } },
        supportingText = below?.let { { Text(stringResource(it)) } }, isError = error != null,
        singleLine = lines == 1, minLines = lines, keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

@Composable
fun VolunteerProfilePanel(state: VolunteerState, onEdit: (VolunteerForm) -> Unit, onAreaSearch: (String) -> Unit,
    onUseArea: () -> Unit, onRemoveArea: () -> Unit, onSave: () -> Unit, onDelete: () -> Unit,
    onLoadCurrent: () -> Unit, onRetry: () -> Unit) {
    val form = state.form
    if (form == null) {
        if (state.work != null) Status(R.string.volunteer_loading, "volunteer.loading")
        state.failure?.let {
            Status(failureText(it), "volunteer.failure", error = true)
            Button(onClick = onRetry, modifier = Modifier.testTag("volunteer.retry")) {
                Text(stringResource(R.string.volunteer_retry))
            }
        }
        return
    }
    val idle = state.work == null
    fun problem(field: ProfileField, @StringRes text: Int) = text.takeIf { field in state.problems }
    var confirmDelete by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading(R.string.volunteer_public_heading)
        Text(stringResource(R.string.volunteer_public_help))
        Field(form.displayName, R.string.volunteer_display_name, "volunteer.name", idle,
            problem(ProfileField.NAME, R.string.volunteer_error_name)) { onEdit(form.copy(displayName = it)) }
        Text(stringResource(R.string.volunteer_availability))
        ChoiceMenu(form.availability, AVAILABILITY, { knownLabel(it, availabilityLabels) }, idle,
            "volunteer.availability", stringResource(R.string.volunteer_availability)) { onEdit(form.copy(availability = it)) }
        Field(form.bio, R.string.volunteer_bio, "volunteer.bio", idle,
            problem(ProfileField.BIO, R.string.volunteer_error_bio), lines = 3) { onEdit(form.copy(bio = it)) }
        Text(stringResource(R.string.volunteer_capabilities))
        Column {
            // Keeps a capability from a newer version visible, and checked until the member clears it.
            (CAPABILITIES + form.capabilities).distinct().forEach { capability ->
                CheckRow(knownLabel(capability, capabilityLabels), capability in form.capabilities,
                    "volunteer.capability.$capability", idle) { checked ->
                    onEdit(form.copy(capabilities = if (checked) form.capabilities + capability
                        else form.capabilities - capability))
                }
            }
            if (ProfileField.CAPABILITIES in state.problems) {
                Status(R.string.volunteer_error_capabilities, "volunteer.capabilities.error", error = true)
            }
        }
        Field(form.skills, R.string.volunteer_skills, "volunteer.skills", idle,
            problem(ProfileField.SKILLS, R.string.volunteer_error_list), R.string.volunteer_skills_hint,
            R.string.volunteer_comma_help) { onEdit(form.copy(skills = it)) }
        Field(form.languages, R.string.volunteer_languages, "volunteer.languages", idle,
            problem(ProfileField.LANGUAGES, R.string.volunteer_error_languages), R.string.volunteer_languages_hint,
            R.string.volunteer_comma_help) { onEdit(form.copy(languages = it)) }

        Field(form.areaLabel, R.string.volunteer_area_label, "volunteer.area", idle,
            problem(ProfileField.AREA, R.string.volunteer_error_area)) { onEdit(form.copy(areaLabel = it)) }
        Field(state.areaSearch, R.string.volunteer_area_search, "volunteer.areaSearch", idle,
            R.string.volunteer_area_unknown.takeIf { state.areaUnknown },
            help = R.string.volunteer_area_help, onChange = onAreaSearch)
        OutlinedButton(onClick = onUseArea, enabled = idle && state.areaSearch.isNotBlank(),
            modifier = Modifier.testTag("volunteer.useArea")) { Text(stringResource(R.string.volunteer_area_use)) }
        if (form.areaPoint != null) {
            Text(stringResource(R.string.volunteer_area_point))
            Field(form.precisionKm, R.string.volunteer_precision, "volunteer.precision", idle,
                problem(ProfileField.PRECISION, R.string.volunteer_error_precision),
                keyboard = KeyboardType.Decimal) { onEdit(form.copy(precisionKm = it)) }
        }
        if (form.areaLabel.isNotEmpty() || form.areaPoint != null) {
            TextButton(onClick = onRemoveArea, enabled = idle, modifier = Modifier.testTag("volunteer.removeArea")) {
                Text(stringResource(R.string.volunteer_area_remove))
            }
        }
        CheckRow(stringResource(R.string.volunteer_no_address), form.noPermanentAddress, "volunteer.noAddress",
            idle) { onEdit(form.copy(noPermanentAddress = it)) }

        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Heading(R.string.volunteer_private_heading)
                Text(stringResource(R.string.volunteer_private_help))
                Field(form.contactEmail, R.string.volunteer_email, "volunteer.email", idle,
                    problem(ProfileField.EMAIL, R.string.volunteer_error_email),
                    keyboard = KeyboardType.Email) { onEdit(form.copy(contactEmail = it)) }
                Field(form.availabilityWindows, R.string.volunteer_windows, "volunteer.windows", idle,
                    problem(ProfileField.WINDOWS, R.string.volunteer_error_list),
                    help = R.string.volunteer_comma_help) { onEdit(form.copy(availabilityWindows = it)) }
            }
        }

        if (state.problems.isNotEmpty()) Status(R.string.volunteer_check_fields, "volunteer.invalid", error = true)
        if (state.conflict) {
            Status(R.string.volunteer_conflict, "volunteer.conflict", error = true)
            OutlinedButton(onClick = onLoadCurrent, enabled = idle, modifier = Modifier.testTag("volunteer.loadCurrent")) {
                Text(stringResource(R.string.volunteer_load_current))
            }
        }
        // A conflict already has its own message and way out.
        state.failure?.takeUnless { state.conflict && it in setOf("REVISION_CONFLICT", "NOT_FOUND", "IDEMPOTENCY_KEY_REUSED") }
            ?.let { Status(failureText(it), "volunteer.failure", error = true) }
        when (state.work) {
            ProfileWork.LOADING -> Status(R.string.volunteer_loading, "volunteer.loading")
            ProfileWork.SAVING -> Status(R.string.volunteer_saving, "volunteer.working")
            ProfileWork.DELETING -> Status(R.string.volunteer_deleting, "volunteer.working")
            null -> state.notice?.let {
                Status(when (it) {
                    ProfileNotice.PUBLISHED -> R.string.volunteer_published
                    ProfileNotice.UPDATED -> R.string.volunteer_updated
                    ProfileNotice.DELETED -> R.string.volunteer_deleted
                    ProfileNotice.REMOVED -> R.string.volunteer_removed
                }, "volunteer.notice")
            }
        }
        Button(onClick = onSave, enabled = idle, modifier = Modifier.testTag("volunteer.save")) {
            Text(stringResource(if (state.published) R.string.volunteer_save else R.string.volunteer_publish))
        }
        if (state.published) {
            TextButton(onClick = { confirmDelete = true }, enabled = idle, modifier = Modifier.testTag("volunteer.delete")) {
                Text(stringResource(R.string.volunteer_delete))
            }
        }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.volunteer_delete_title)) },
        text = { Text(stringResource(R.string.volunteer_delete_body)) },
        confirmButton = {
            TextButton(onClick = { confirmDelete = false; onDelete() }, modifier = Modifier.testTag("volunteer.delete.confirm")) {
                Text(stringResource(R.string.volunteer_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.volunteer_delete_keep)) }
        })
}
