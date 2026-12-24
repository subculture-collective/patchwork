package org.example.patchwork.shell.travel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.discovery.GeoPoint
import org.example.patchwork.shell.discovery.LocationFailure
import org.example.patchwork.shell.discovery.LocationProblem

enum class TripStep { IDLE, LOCATING, PLANNING }

/** The starting point is deliberately not here. [problem] is a code; "NO_TRIPS" is an answer without one. */
data class TravelState(val choices: TripChoices, val step: TripStep = TripStep.IDLE, val trips: List<Trip> = emptyList(),
    val problem: String? = null)

/** [locate] throws [LocationFailure]. [plan] blocks and throws [TravelFailure]. */
class TravelViewModel(
    private val locate: suspend () -> GeoPoint,
    private val plan: (resourceUri: String, origin: GeoPoint, choices: TripChoices) -> List<Trip>,
    private val now: () -> Instant = Instant::now,
    scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel(scope) {
    var state by mutableStateOf(fresh())
        private set
    private var resourceUri = ""
    private var request: Job? = null
    private var generation = 0

    private fun fresh() = TravelState(TripChoices(defaultTripTime(now())))

    /** Starts over for another listing, or for one that was closed. */
    fun open(uri: String) {
        if (uri == resourceUri) return
        close()
        resourceUri = uri
    }

    /** The listing was left: a request still running is dropped, and nothing of it is shown. */
    fun close() {
        cancel()
        resourceUri = ""
        state = fresh()
    }

    /** Changed choices make the trips on screen answers to another question. */
    fun choose(choices: TripChoices) {
        cancel()
        state = TravelState(choices)
    }

    /** The person did not allow the location. */
    fun refused(problem: LocationProblem) {
        cancel()
        state = TravelState(state.choices, problem = locationCode(problem))
    }

    /** Finds the phone once and asks for trips from there. Call only once location permission is granted. */
    fun find() {
        val uri = resourceUri.ifEmpty { return }
        cancel()
        val ticket = generation
        val choices = state.choices
        state = TravelState(choices, TripStep.LOCATING)
        request = viewModelScope.launch {
            val result = try {
                val origin = locate()
                ensureActive()
                if (ticket != generation) return@launch
                if (!CoveredArea.covers(origin.latitude, origin.longitude)) TravelState(choices, problem = "OUTSIDE_AREA")
                else {
                    state = TravelState(choices, TripStep.PLANNING)
                    val trips = withContext(io) { plan(uri, origin, choices) }
                    TravelState(choices, trips = trips, problem = if (trips.isEmpty()) "NO_TRIPS" else null)
                }
            } catch (failure: LocationFailure) {
                TravelState(choices, problem = locationCode(failure.problem))
            } catch (failure: TravelFailure) {
                TravelState(choices, problem = failure.code)
            }
            if (ticket == generation) state = result
        }
    }

    private fun cancel() {
        ++generation
        request?.cancel()
        request = null
    }

    private fun locationCode(problem: LocationProblem) = "LOCATION_${problem.name}"
}
