package org.example.patchwork.shell.about

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R

/** What the app is built from, with the file in `assets/licenses` that has its text. Names are not translated. */
private val licenses = listOf(
    "MapLibre Native" to "maplibre-native",
    "MapLibre Java" to "maplibre-java",
    "MapLibre Gestures for Android" to "maplibre-gestures",
    "Protomaps Basemaps" to "protomaps-basemaps",
    "Noto Sans" to "noto-sans",
    "AndroidX, Jetpack Compose, Kotlin, OkHttp, Okio, Gson, Timber" to "apache-2.0"
)

/** The licenses the app has to show, on the About screen. */
@Composable
internal fun Licenses() {
    var listed by rememberSaveable { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf("") }
    OutlinedButton(onClick = { listed = !listed }, modifier = Modifier.testTag("about.licenses")) {
        Text(stringResource(R.string.licenses_title))
    }
    if (!listed) return
    Text(stringResource(R.string.licenses_map_data))
    Text(stringResource(R.string.licenses_intro))
    licenses.forEach { (name, file) ->
        TextButton(onClick = { open = if (open == file) "" else file }, modifier = Modifier.testTag("license.$file")) { Text(name) }
        if (open == file) LicenseText(file)
    }
}

@Composable
private fun LicenseText(file: String) {
    val assets = LocalContext.current.assets
    val paragraphs by produceState(emptyList<String>(), file) {
        value = withContext(Dispatchers.IO) {
            assets.open("licenses/$file.txt").bufferedReader().use { it.readText() }
                .replace("```", "").split(Regex("\n\\s*\n")).map(String::trim).filter(String::isNotEmpty)
        }
    }
    if (paragraphs.isEmpty()) Text(stringResource(R.string.licenses_loading))
    // One text for each paragraph: the longest file is too tall for a single one.
    paragraphs.forEachIndexed { index, text ->
        Text(text, if (index == 0) Modifier.testTag("license.text") else Modifier, style = MaterialTheme.typography.bodySmall)
    }
}
