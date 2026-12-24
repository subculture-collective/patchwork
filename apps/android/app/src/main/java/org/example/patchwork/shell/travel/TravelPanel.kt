package org.example.patchwork.shell.travel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.LocationProblem
import org.example.patchwork.shell.discovery.approximatePosition
import org.example.patchwork.shell.posting.pickTime
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayLocale

/**
 * The trip planner of one listing, whose published address is at [latitude] and [longitude].
 * [directions] opens that address in the phone's map app.
 */
@Composable
fun TravelSection(resourceUri: String, latitude: Double, longitude: Double, directions: () -> Unit) {
    // The server plans trips in one area only, so elsewhere the location is not asked for.
    if (!CoveredArea.covers(latitude, longitude)) {
        TravelHeading()
        Problem("OUTSIDE_AREA", directions)
        return
    }
    val context = LocalContext.current
    val app = context.applicationContext
    val model: TravelViewModel = viewModel {
        TravelViewModel({ approximatePosition(app) }, TravelApi(BuildConfig.API_BASE_URL)::plan)
    }
    DisposableEffect(model, resourceUri) {
        model.open(resourceUri)
        // Turning the phone keeps the choices and the trips on screen.
        onDispose { if (context.activity()?.isChangingConfigurations != true) model.close() }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.find()
        else model.refused(if (context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true)
            LocationProblem.DENIED else LocationProblem.BLOCKED)
    }
    TravelPanel(model.state, model::choose, {
        // Android asks only here, after the person presses the button.
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) model.find()
        else permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
    }, directions) { current, picked ->
        pickTime(context, current.toString()) { picked(LocalDateTime.parse(it)) }
    }
}

private fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

@Composable
private fun TravelHeading() {
    HorizontalDivider()
    Text(stringResource(R.string.travel_title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

private val problemTexts = mapOf(
    "LOCATION_DENIED" to R.string.travel_location_denied, "LOCATION_BLOCKED" to R.string.travel_location_blocked,
    "LOCATION_OFF" to R.string.travel_location_off, "LOCATION_UNAVAILABLE" to R.string.travel_location_unavailable,
    "LOCATION_TIMEOUT" to R.string.travel_location_unavailable, "LOCATION_AIRPLANE" to R.string.travel_location_airplane,
    "OUTSIDE_AREA" to R.string.travel_outside_area, "NO_TRIPS" to R.string.travel_no_trips,
    "OFFLINE" to R.string.travel_offline, "RATE_LIMITED" to R.string.travel_rate_limited,
    "ROUTING_BUSY" to R.string.travel_busy, "ROUTING_TIMEOUT" to R.string.travel_timeout,
    "ROUTING_UNAVAILABLE" to R.string.travel_unavailable, "ROUTING_INVALID_RESPONSE" to R.string.travel_no_answer,
    "ROUTING_DESTINATION_UNAVAILABLE" to R.string.travel_no_destination,
    "INVALID_TRAVEL_REQUEST" to R.string.travel_invalid)

/** Why there is no trip, with the way that still works. */
@Composable
private fun Problem(code: String, directions: () -> Unit) {
    Text(stringResource(problemTexts[code] ?: R.string.travel_failed),
        Modifier.testTag("travel.problem").semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton(onClick = directions, modifier = Modifier.fillMaxWidth().testTag("travel.directions")) {
        Text(stringResource(R.string.travel_directions))
    }
}

/** The web planner's form and results. Only the plan button asks for the location or sends anything. */
@Composable
fun TravelPanel(state: TravelState, choose: (TripChoices) -> Unit, find: () -> Unit, directions: () -> Unit,
    pick: (current: LocalDateTime, picked: (LocalDateTime) -> Unit) -> Unit) {
    val choices = state.choices
    val idle = state.step == TripStep.IDLE
    val locale = displayLocale()
    fun clock(time: Instant) = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
        .format(time.atZone(travelZone))

    TravelHeading()
    Text(stringResource(R.string.travel_privacy))
    Text(stringResource(R.string.travel_zone), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.travel_mode))
    val walk = stringResource(R.string.travel_walk)
    val transit = stringResource(R.string.travel_transit)
    ChoiceMenu(choices.walkOnly, listOf(false, true), { if (it) walk else transit }, idle, "travel.mode") {
        choose(choices.copy(walkOnly = it))
    }
    CheckRow(stringResource(R.string.travel_arrive_by), choices.arriveBy, "travel.arriveBy", idle) {
        choose(choices.copy(arriveBy = it))
    }
    Text(stringResource(if (choices.arriveBy) R.string.travel_arrive_at else R.string.travel_depart_at))
    OutlinedButton(onClick = { pick(choices.time) { choose(choices.copy(time = it)) } }, enabled = idle,
        modifier = Modifier.testTag("travel.time")) {
        Text(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale)
            .format(choices.time))
    }
    CheckRow(stringResource(R.string.travel_wheelchair), choices.wheelchair, "travel.wheelchair", idle) {
        choose(choices.copy(wheelchair = it))
    }
    Button(onClick = find, enabled = idle, modifier = Modifier.fillMaxWidth().testTag("travel.plan")) {
        Text(stringResource(when (state.step) {
            TripStep.LOCATING -> R.string.travel_locating
            TripStep.PLANNING -> R.string.travel_planning
            TripStep.IDLE -> R.string.travel_use_location
        }))
    }
    state.problem?.let { Problem(it, directions) }
    if (state.trips.isNotEmpty()) Text(stringResource(R.string.travel_options),
        Modifier.testTag("travel.options").semantics { heading(); liveRegion = LiveRegionMode.Polite })
    state.trips.forEachIndexed { index, trip ->
        Text(stringResource(R.string.travel_option, index + 1), Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.travel_summary, clock(trip.start), clock(trip.end), minutes(trip.durationSeconds)),
            Modifier.testTag("travel.trip.$index"))
        trip.legs.forEachIndexed { leg, part ->
            val mode = modeLabels[part.mode]?.let { stringResource(it) } ?: stringResource(R.string.travel_mode_other)
            Text(listOf(clock(part.start), if (part.route.isEmpty()) mode else "$mode ${part.route}",
                stringResource(R.string.travel_minutes, minutes(part.durationSeconds)),
                stringResource(R.string.travel_from_to, part.from, part.to)).joinToString(" · "),
                Modifier.testTag("travel.leg.$index.$leg"))
        }
    }
}

private val modeLabels = mapOf("WALK" to R.string.travel_mode_walk, "BUS" to R.string.travel_mode_bus,
    "SUBWAY" to R.string.travel_mode_subway, "RAIL" to R.string.travel_mode_rail, "TRAM" to R.string.travel_mode_tram,
    "FERRY" to R.string.travel_mode_ferry)

private fun minutes(seconds: Long) = Math.round(seconds / 60.0).toInt()
