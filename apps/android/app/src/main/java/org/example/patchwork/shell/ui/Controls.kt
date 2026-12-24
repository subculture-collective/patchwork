package org.example.patchwork.shell.ui

import android.app.LocaleManager
import android.content.res.Resources
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.example.patchwork.shell.R

/** A button that shows the current choice and opens a menu of the others. */
@Composable
internal fun <T> ChoiceMenu(selected: T, choices: List<T>, label: @Composable (T) -> String,
    enabled: Boolean, tag: String, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.testTag(tag)) { Text(label(selected)) }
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

@Composable
internal fun phoneLocale(): Locale {
    val context = LocalContext.current
    return if (Build.VERSION.SDK_INT >= 33) context.getSystemService(LocaleManager::class.java).systemLocales[0]
        else Resources.getSystem().configuration.locales[0]
}

/** A server time in the phone's own date format, whatever language the app uses. */
@Composable
internal fun displayTime(value: String): String {
    val locale = phoneLocale()
    return runCatching {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale).format(Date.from(Instant.parse(value)))
    }.getOrNull() ?: stringResource(R.string.discovery_time_unknown)
}

/** A server date without the time. [utcDay] keeps the recorded day in every timezone. */
@Composable
internal fun displayDate(value: String, utcDay: Boolean = false): String {
    val locale = phoneLocale()
    return runCatching {
        DateFormat.getDateInstance(DateFormat.MEDIUM, locale).apply { if (utcDay) timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date.from(Instant.parse(value)))
    }.getOrNull() ?: stringResource(R.string.discovery_time_unknown)
}
