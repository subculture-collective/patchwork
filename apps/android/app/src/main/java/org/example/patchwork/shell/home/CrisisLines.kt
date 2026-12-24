package org.example.patchwork.shell.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.listing.PhoneApps

private val lines = listOf("911" to R.string.home_911, "988" to R.string.home_988, "211" to R.string.home_211)

/** Opens the phone's dialer, browser or mail app. It returns false when the phone has none for it. */
@Composable
fun phoneApps(): (ListingAction) -> Boolean {
    val context = LocalContext.current
    return remember(context) { PhoneApps(context) }::perform
}

/**
 * National phone lines for needs a directory cannot meet in time. They are part of the app, so they
 * need no account, network or loading. A press only fills in the dialer; the person places the call.
 */
@Composable
fun CrisisLines(act: (ListingAction) -> Boolean = phoneApps()) {
    var unopened by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.home_urgent_heading), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge)
        lines.forEach { (number, help) ->
            Button(onClick = { unopened = number.takeUnless { act(ListingAction.Open("tel:$number")) } },
                modifier = Modifier.fillMaxWidth().testTag("crisis.$number")) {
                Text(stringResource(R.string.home_call, number))
            }
            Text(stringResource(help))
        }
        unopened?.let { Text(stringResource(R.string.listing_unopened, it), Modifier.testTag("crisis.unopened")) }
    }
}
