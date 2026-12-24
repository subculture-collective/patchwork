package org.example.patchwork.shell.location

import android.Manifest
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayTime
import org.example.patchwork.shell.ui.openAppSettings

/** The member's one place to share an exact location. A screen shows [LocationScreen] while this has a target. */
@Composable
fun locationModel(member: Member): LocationViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel { LocationViewModel(WebRtcPeers(context), PhonePositions(context)) { LocationApi(member.api, it) } }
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
    // The phone's question about the precise location comes from here and from nowhere else in the app.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { model.answered() }
    model.target?.let {
        LocationPanel(it.name, model.state, model, share = {
            // Android wants to be asked for both, and lets the person choose the approximate one.
            if (model.share()) permission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }, settings = { activity?.openAppSettings() })
    }
}

@Composable
fun LocationPanel(name: String, state: LocationState, actions: LocationActions, share: () -> Unit, settings: () -> Unit) {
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
    if (state.phase == Phase.CONFIRMED) Own(name, state.own, actions, share, settings)
    state.received?.let { Received(it, state.receivedAge) }
    // Without a relay there is nothing to try again.
    if (state.running || state.ending == Ending.UNAVAILABLE) return
    listOf(R.string.location_connection, R.string.location_separate, R.string.location_times, R.string.location_ends)
        .forEach { Text(stringResource(it)) }
    Button(onClick = actions::start, modifier = Modifier.testTag("location.start")) { Text(stringResource(R.string.location_start)) }
}

/** This person's own location: what a press sends, what was sent, and why nothing is being sent. */
@Composable
private fun Own(name: String, own: OwnSharing, actions: LocationActions, share: () -> Unit, settings: () -> Unit) {
    when (own.sharing) {
        Sharing.LOOKING -> stringResource(R.string.location_looking)
        Sharing.SENDING -> stringResource(R.string.location_sending, name)
        Sharing.OFF -> own.trouble?.let { stringResource(troubleText(it)) }
    }?.let { Text(it, Modifier.testTag("location.own").semantics { liveRegion = LiveRegionMode.Polite }) }
    own.sent?.let {
        Text(stringResource(R.string.location_sent, displayTime(it.capturedAt), DateUtils.formatElapsedTime(it.secondsAgo),
            it.accuracyMeters), Modifier.testTag("location.sent"))
        if (own.sharing == Sharing.OFF) Text(stringResource(R.string.location_sent_stays))
    }
    if (own.sharing != Sharing.OFF) {
        OutlinedButton(onClick = actions::stopSharing, modifier = Modifier.testTag("location.stopSharing")) {
            Text(stringResource(R.string.location_stop_sharing))
        }
        return
    }
    if (own.trouble == Trouble.ENOUGH) return
    if (own.trouble in listOf(Trouble.REFUSED, Trouble.APPROXIMATE, Trouble.TAKEN_AWAY)) {
        Text(stringResource(R.string.location_settings_help))
        TextButton(onClick = settings, modifier = Modifier.testTag("location.settings")) {
            Text(stringResource(R.string.location_settings))
        }
    }
    Text(stringResource(R.string.location_share_about, name, SEND_MILLIS / 1000, SENDS_AT_MOST), Modifier.testTag("location.about"))
    Button(onClick = share, modifier = Modifier.testTag("location.share")) { Text(stringResource(R.string.location_share)) }
}

/** Where the other person's position stops counting as fresh: they can have walked about 80 metres. */
private const val RECEIVED_FRESH_SECONDS = 60L

@Composable
private fun Received(location: SharedLocation, age: Long) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("location.received")) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.location_received), style = MaterialTheme.typography.titleMedium)
            Text(String.format(Locale.ROOT, "%.6f, %.6f", location.latitude, location.longitude))
            Text(displayTime(location.capturedAt), style = MaterialTheme.typography.bodySmall)
            Text(if (age < 3600) stringResource(R.string.location_received_age, DateUtils.formatElapsedTime(age))
                else stringResource(R.string.location_received_long_ago), Modifier.testTag("location.age"))
            if (age >= RECEIVED_FRESH_SECONDS) Text(stringResource(R.string.location_received_old), Modifier.testTag("location.old"))
            Text(stringResource(R.string.location_cleared), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@StringRes
private fun troubleText(trouble: Trouble): Int = when (trouble) {
    Trouble.REFUSED -> R.string.location_trouble_refused
    Trouble.APPROXIMATE -> R.string.location_trouble_approximate
    Trouble.TAKEN_AWAY -> R.string.location_trouble_taken_away
    Trouble.SWITCHED_OFF -> R.string.location_trouble_off
    Trouble.NOT_FOUND -> R.string.location_trouble_not_found
    Trouble.ENOUGH -> R.string.location_trouble_enough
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
