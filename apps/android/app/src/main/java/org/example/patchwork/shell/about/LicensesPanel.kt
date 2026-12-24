package org.example.patchwork.shell.about

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R

/**
 * One thing the app is built from: its name on screen, the file in `assets/licenses` with its text, and the
 * libraries in the release build that the file covers, as the start of `group:name:version`.
 */
internal class License(val name: String, val file: String, vararg val libraries: String)

/** Names are not translated. `LicensesTest` fails when a library in the release build is not covered here. */
internal val licenses = listOf(
    License("MapLibre Native", "maplibre-native", "org.maplibre.gl:android-sdk-opengl:"),
    License("MapLibre Java", "maplibre-java", "org.maplibre.gl:android-sdk-geojson:", "org.maplibre.gl:android-sdk-turf:"),
    License("MapLibre Gestures for Android", "maplibre-gestures", "org.maplibre.gl:maplibre-android-gestures:"),
    License("Protomaps Basemaps", "protomaps-basemaps"),
    License("Noto Sans", "noto-sans"),
    // The name has the version the file was written for.
    License("WebRTC 150.7871.10", "webrtc", "io.github.webrtc-sdk:android-prefixed-stripped:"),
    License("Google Play services", "google-play-services", "com.google.android.gms:",
        "com.google.firebase:firebase-iid-interop:", "com.google.firebase:firebase-measurement-connector:"),
    License("AndroidX, Jetpack Compose, Kotlin, OkHttp, Okio, Gson, Timber, Firebase", "apache-2.0",
        "androidx.", "org.jetbrains:annotations:", "org.jetbrains.kotlin:", "org.jetbrains.kotlinx:",
        "com.squareup.okhttp3:", "com.squareup.okio:", "com.google.code.gson:", "com.google.guava:listenablefuture:",
        "com.jakewharton.timber:", "com.google.android.datatransport:", "com.google.errorprone:error_prone_annotations:",
        "javax.inject:javax.inject:",
        // Named one by one, because two others in this group have another license.
        "com.google.firebase:firebase-annotations:", "com.google.firebase:firebase-common:", "com.google.firebase:firebase-components:",
        "com.google.firebase:firebase-datatransport:", "com.google.firebase:firebase-encoders:", "com.google.firebase:firebase-encoders-json:",
        "com.google.firebase:firebase-encoders-proto:", "com.google.firebase:firebase-installations:",
        "com.google.firebase:firebase-installations-interop:", "com.google.firebase:firebase-messaging:")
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
    licenses.forEach { license ->
        val file = license.file
        TextButton(onClick = { open = if (open == file) "" else file }, modifier = Modifier.testTag("license.$file")) {
            Text(license.name)
        }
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
        val tag = if (index == 0) Modifier.testTag("license.text") else Modifier
        // "# name" starts the part about one piece of software. TalkBack can jump from heading to heading.
        if (text.startsWith("# ")) {
            Text(text.removePrefix("# "), tag.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        } else {
            Text(text, tag, style = MaterialTheme.typography.bodySmall)
        }
    }
}
