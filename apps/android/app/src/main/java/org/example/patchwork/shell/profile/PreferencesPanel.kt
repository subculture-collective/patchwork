package org.example.patchwork.shell.profile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu

private val audienceLabels = mapOf("public" to R.string.preferences_visibility_public,
    "authenticated" to R.string.preferences_visibility_authenticated, "hidden" to R.string.preferences_hidden)
private val languageLabels = mapOf("en" to R.string.preferences_english, "es" to R.string.preferences_spanish)
private val sharingLabels = mapOf("approximate" to R.string.preferences_approximate, "hidden" to R.string.preferences_hidden)

private fun failureText(code: String) =
    if (code == "INVALID_ACCOUNT_PREFERENCES") R.string.preferences_rejected else memberFailureText(code)

@Composable
fun PreferencesPanel(state: PreferencesState, onEdit: (PreferenceValues) -> Unit, onLanguage: (String) -> Unit,
    onSave: () -> Unit, onRetry: () -> Unit) {
    val values = state.values
    if (values == null) {
        if (state.busy) Status(R.string.preferences_loading, "preferences.loading")
        state.failure?.let {
            Status(failureText(it), "preferences.failure", error = true)
            Button(onClick = onRetry, modifier = Modifier.testTag("preferences.retry")) {
                Text(stringResource(R.string.volunteer_retry))
            }
        }
        return
    }
    val idle = !state.busy
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.preferences_visibility))
        ChoiceMenu(values.audience, AUDIENCES, { knownLabel(it, audienceLabels) }, idle, "preferences.visibility",
            stringResource(R.string.preferences_visibility)) {
            onEdit(values.copy(audience = it))
        }
        Text(stringResource(R.string.preferences_language))
        ChoiceMenu(values.language, LANGUAGES, { knownLabel(it, languageLabels) }, idle, "preferences.language",
            stringResource(R.string.preferences_language), onLanguage)
        Text(stringResource(R.string.preferences_language_help), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.preferences_location))
        ChoiceMenu(values.sharing, LOCATION_SHARING, { knownLabel(it, sharingLabels) }, idle, "preferences.location",
            stringResource(R.string.preferences_location)) {
            onEdit(values.copy(sharing = it))
        }
        Text(stringResource(R.string.preferences_preview, knownLabel(values.audience, audienceLabels),
            knownLabel(values.sharing, sharingLabels)), Modifier.testTag("preferences.preview"))
        CheckRow(stringResource(R.string.preferences_no_address), values.noPermanentAddress, "preferences.noAddress",
            idle) { onEdit(values.copy(noPermanentAddress = it)) }
        state.failure?.let { Status(failureText(it), "preferences.failure", error = true) }
        if (state.busy) Status(R.string.preferences_saving, "preferences.saving")
        if (state.saved) Status(R.string.preferences_saved, "preferences.saved")
        Button(onClick = onSave, enabled = idle, modifier = Modifier.testTag("preferences.save")) {
            Text(stringResource(R.string.preferences_save))
        }
    }
}
