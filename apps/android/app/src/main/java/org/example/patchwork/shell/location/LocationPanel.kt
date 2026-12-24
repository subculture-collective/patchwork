package org.example.patchwork.shell.location

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayTime

/** The member's one place to share an exact location. A screen shows [LocationScreen] while this has a target. */
@Composable
fun locationModel(member: Member): LocationViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel { LocationViewModel(WebRtcPeers(context)) { LocationApi(member.api, it) } }
}

@Composable
fun LocationScreen(model: LocationViewModel) {
    val activity = LocalView.current.context.activity()
    SecureWindow()
    BackHandler { model.close() }
    // Turning the phone only draws the screen again. Everything else that takes it away ends the sharing.
    LifecycleStartEffect(model) {
        onStopOrDispose { if (activity?.isChangingConfigurations != true) model.leave() }
    }
    DisposableEffect(model) {
        onDispose { if (activity?.isChangingConfigurations != true) model.close() }
    }
    model.target?.let { LocationPanel(it.name, model.state, model) }
}

/** [trying] adds a button that sends a made-up location. No build for the public has it. */
@Composable
fun LocationPanel(name: String, state: LocationState, actions: LocationActions, trying: Boolean = BuildConfig.DEBUG) {
    TextButton(onClick = actions::close, modifier = Modifier.testTag("location.back")) { Text(stringResource(R.string.shell_back)) }
    Text(stringResource(R.string.location_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.location_with, name), Modifier.testTag("location.with"))
    // Above everything that can grow, so it never moves away.
    if (state.running) Button(onClick = actions::stop, modifier = Modifier.testTag("location.stop")) {
        Text(stringResource(R.string.location_stop))
    }
    (state.ending?.let(::endingText) ?: when (state.phase) {
        Phase.AGREEING -> R.string.location_agreeing
        Phase.WAITING -> R.string.location_waiting
        Phase.CONNECTING -> R.string.location_connecting
        Phase.CONFIRMED -> R.string.location_connected
        Phase.IDLE, Phase.ENDED -> null
    })?.let {
        Text(stringResource(it), Modifier.testTag("location.status").semantics { liveRegion = LiveRegionMode.Polite })
    }
    state.secondsLeft?.let {
        Text(stringResource(R.string.location_time_left, DateUtils.formatElapsedTime(it)), Modifier.testTag("location.left"))
    }
    if (state.phase == Phase.CONFIRMED) {
        Text(stringResource(R.string.location_not_yours), Modifier.testTag("location.notYours"))
        if (trying) OutlinedButton(onClick = actions::sendMadeUp, modifier = Modifier.testTag("location.try")) {
            Text(stringResource(R.string.location_send_made_up))
        }
    }
    state.received?.let { Received(it) }
    // Without a relay there is nothing to try again.
    if (state.running || state.ending == Ending.UNAVAILABLE) return
    listOf(R.string.location_connection, R.string.location_not_yours, R.string.location_times, R.string.location_ends)
        .forEach { Text(stringResource(it)) }
    Button(onClick = actions::start, modifier = Modifier.testTag("location.start")) { Text(stringResource(R.string.location_start)) }
}

@Composable
private fun Received(location: SharedLocation) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("location.received")) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.location_received), style = MaterialTheme.typography.titleMedium)
            Text(String.format(Locale.ROOT, "%.6f, %.6f", location.latitude, location.longitude))
            Text(displayTime(location.capturedAt), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.location_cleared), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@StringRes
internal fun endingText(ending: Ending): Int = when (ending) {
    Ending.STOPPED -> R.string.location_ended_stopped
    Ending.LEFT -> R.string.location_ended_left
    Ending.UNAVAILABLE -> R.string.location_unavailable
    Ending.PAUSED -> R.string.location_ended_paused
    Ending.NOT_ALLOWED -> R.string.location_ended_not_allowed
    Ending.OFFLINE -> R.string.location_ended_offline
    Ending.NOBODY_CAME -> R.string.location_ended_nobody
    Ending.SESSION_OVER -> R.string.location_ended_session
    Ending.EXPIRED -> R.string.location_ended_expired
    Ending.TIMED_OUT -> R.string.location_ended_time_limit
    Ending.INTERRUPTED -> R.string.location_ended_interrupted
    Ending.FAILED -> R.string.location_ended_failed
    Ending.INVALID_DATA -> R.string.location_ended_invalid
}
