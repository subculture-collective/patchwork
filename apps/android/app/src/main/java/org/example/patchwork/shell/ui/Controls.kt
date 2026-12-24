package org.example.patchwork.shell.ui

import android.app.LocaleManager
import android.content.res.Resources
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.example.patchwork.shell.R

@Composable
internal fun <T> ChoiceMenu(selected: T, choices: List<T>, label: @Composable (T) -> String,
    enabled: Boolean, tag: String, select: (T) -> Unit) = ChoiceMenu(selected, choices, label, enabled, tag, null, select)

/**
 * A button that shows the current choice and opens a menu of the others. Where the choice alone does not say what it
 * answers, such as "Yes", a screen reader says the [question] first. The caller shows it above the button.
 */
@Composable
internal fun <T> ChoiceMenu(selected: T, choices: List<T>, label: @Composable (T) -> String,
    enabled: Boolean, tag: String, question: String?, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = label(selected)
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.testTag(tag).semantics {
            if (question != null) {
                contentDescription = question
                stateDescription = current
            }
        }) { Text(current) }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { choice -> DropdownMenuItem(text = { Text(label(choice)) },
                onClick = { expanded = false; select(choice) }, modifier = Modifier.testTag("$tag.$choice")) }
        }
    }
}

/** A checkbox whose whole row, label included, is one accessible control. */
@Composable
internal fun CheckRow(label: String, checked: Boolean, tag: String, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag)
        .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).padding(vertical = 8.dp)) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp))
    }
}

/** For dates, times and numbers: the app's language, so that months match the text, in the phone's regional style. */
@Composable
internal fun displayLocale(): Locale {
    val context = LocalContext.current
    val phone = if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java).systemLocales[0]
        else Resources.getSystem().configuration.locales[0]
    return displayLocale(LocalConfiguration.current.locales[0], phone)
}

/** [phone] with the language of [app]. Its region and settings, such as the calendar or the digits, stay. */
internal fun displayLocale(app: Locale, phone: Locale): Locale =
    if (app.language == phone.language) phone
    // The script belongs to the phone's language, such as the characters of Chinese.
    else Locale.Builder().setLanguageTag(phone.toLanguageTag()).setLanguage(app.language).setScript(null).build()

/** A server time in the app's language and the phone's regional style. */
@Composable
internal fun displayTime(value: String): String {
    val locale = displayLocale()
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date.from(Instant.parse(value)))
    }.getOrNull() ?: stringResource(R.string.discovery_time_unknown)
}

/** A server date without the time. [utcDay] keeps the recorded day in every timezone. */
@Composable
internal fun displayDate(value: String, utcDay: Boolean = false): String {
    val locale = displayLocale()
    return runCatching {
        DateFormat.getDateInstance(DateFormat.MEDIUM, locale).apply { if (utcDay) timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date.from(Instant.parse(value)))
    }.getOrNull() ?: stringResource(R.string.discovery_time_unknown)
}
