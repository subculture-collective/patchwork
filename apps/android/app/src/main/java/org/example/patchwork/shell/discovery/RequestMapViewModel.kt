package org.example.patchwork.shell.discovery

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.example.patchwork.shell.BuildConfig
import org.json.JSONObject

/** Where the map should go next: to fit [box], or straight to a zoom around the point it shows. */
data class MapMove(val box: MapBox?, val zoom: Double)

data class RequestMapState(
    val level: MapLevel = MapLevel.STATES,
    /** The state or county someone opened. The ZIP they chose is in the list's own query. */
    val focus: MapArea? = null, val zip: MapArea? = null,
    val areas: MapAreas? = null, val countsFailed: Boolean = false,
    val files: MapFiles? = null, val unavailable: Boolean = false, val drawn: Boolean = false,
    /** Map files whose last try failed. */
    val failed: Set<HttpUrl> = emptySet(),
    /** Counts the times the map was asked to start again, so that each one starts a new map. */
    val attempt: Int = 0,
    val camera: MapCamera? = null, val view: MapBox? = null, val move: MapMove? = MapMove(CONTIGUOUS_STATES, 0.0)
) {
    val tilesFailed get() = files != null && files.archive in failed
    val boundariesFailed get() = files != null && failed.any { it != files.archive }
    val listed: List<MapArea> get() = areas?.listed(level, focus, view).orEmpty()
}

internal val CONTIGUOUS_STATES = MapBox(-124.8, 24.5, -66.9, 49.4)

/**
 * The map beside the list. It keeps its place in memory only, while the app runs. It never knows the
 * phone's position: [open] takes the list's query, which does not hold it.
 */
open class RequestMapViewModel @JvmOverloads constructor(application: Application,
    api: String = BuildConfig.API_BASE_URL, private val web: String = BuildConfig.WEB_ORIGIN) : AndroidViewModel(application) {
    protected val geography by lazy { bundledGeography(application.assets) }
    protected val repository by lazy { publicRepository(application, geography, api) }
    private val places by lazy {
        MapPlaces(geography, MapPlaces.bounds(JSONObject(application.assets.open("map/state-bounds.json").bufferedReader().use { it.readText() })))
    }
    var state by mutableStateOf(RequestMapState())
        protected set
    open val maxZoom = MAX_ZOOM
    private var query: DiscoveryQuery? = null
    private var counting: Job? = null
    private var finding: Job? = null

    /** Shows the counts for the list's [next] query and goes to the ZIP or county it names. */
    open fun open(next: DiscoveryQuery) {
        findFiles()
        // The page, and a saved point the map leaves out, change nothing here.
        val asked = next.copy(page = 1, savedCenter = null, radiusKm = 0)
        val last = query
        if (asked == last) return
        query = asked
        state = state.copy(areas = null, countsFailed = false)
        counting?.cancel()
        counting = viewModelScope.launch {
            val chosen = withContext(Dispatchers.Default) {
                runCatching {
                    if (asked.postalCode.isNotEmpty()) places.zip(asked.postalCode)
                    else asked.countyId.takeIf { it.isNotEmpty() }?.let { places.county(geography.countyKey(it)) }
                }.getOrNull()
            }
            val zip = chosen?.takeIf { it.level == MapLevel.ZIPS }
            state = state.copy(zip = zip)
            if (chosen != null && (asked.postalCode != last?.postalCode || asked.countyId != last.countyId)) {
                state = state.copy(focus = if (zip != null) places.county(zip.countyId) else chosen,
                    level = MapLevel.ZIPS, move = MapMove(chosen.box, MapLevel.ZIPS.inside))
            }
            val areas = withContext(Dispatchers.IO) { runCatching { places.areas(repository.mapCounts(asked)) } }.getOrNull()
            state = state.copy(areas = areas, countsFailed = areas == null)
        }
    }

    protected fun findFiles() {
        if (state.files != null || finding != null || state.unavailable) return
        finding = viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { runCatching { MapFiles.load(web) }.also { places } }.getOrNull()
            finding = null
            if (files == null) unavailable() else state = state.copy(files = files)
        }
    }

    /** Tries everything that failed again. The address of the map may have changed, so it is read again too. */
    open fun retry() {
        if (state.unavailable || state.tilesFailed || state.boundariesFailed) {
            state = state.copy(files = null, unavailable = false, drawn = false, failed = emptySet(),
                attempt = state.attempt + 1)
            findFiles()
        }
        if (state.countsFailed) query?.let { query = null; open(it) }
    }

    /** Opens a state or a county, from the map or from its button. */
    fun focus(area: MapArea) {
        val next = if (area.level == MapLevel.STATES) MapLevel.COUNTIES else MapLevel.ZIPS
        state = state.copy(focus = area, level = next, move = MapMove(area.box, next.inside))
    }

    fun level(level: MapLevel) {
        // A county is not open any more once its state, or the whole country, is on screen.
        val focus = state.focus?.let { if (level == MapLevel.STATES) null else if (level == MapLevel.COUNTIES) places.state(it.stateId) else it }
        state = state.copy(level = level, focus = focus, move = MapMove(null, level.zoom))
    }

    fun zoom(by: Double) {
        val zoom = (state.move?.zoom ?: state.camera?.zoom ?: return) + by
        state = state.copy(move = MapMove(null, zoom.coerceIn(MIN_ZOOM, maxZoom)))
    }

    /** The map stands still at [camera] and shows [view]. */
    open fun moved(camera: MapCamera, view: MapBox) {
        state = state.copy(camera = camera, view = view, level = MapLevel.at(camera.zoom),
            focus = state.focus?.takeIf { view.meets(it.box) })
    }
    open fun arrived(move: MapMove) { if (state.move == move) state = state.copy(move = null) }

    fun drawn() { state = state.copy(drawn = true) }
    /** The drawn map left the screen. The next one has to prove itself again. */
    fun closed() { state = state.copy(drawn = false) }
    open fun unavailable() { state = state.copy(files = null, unavailable = true, drawn = false, view = null) }
    fun read(file: HttpUrl, read: Boolean) {
        // Nothing is on screen yet that would be worth keeping without the archive.
        if (!read && file == state.files?.archive && !state.drawn) unavailable()
        else state = state.copy(failed = if (read) state.failed - file else state.failed + file)
    }

    /**
     * The files and counts the map draws now, or nothing new before the first camera position and while
     * the map is about to move: the level is already the next one then, and the view still the old one.
     */
    fun drawing(): MapDrawing? {
        val view = state.view?.takeIf { state.move == null } ?: return null
        val counted = state.areas?.byLevel
        val near = places.visibleStates(view)
        val zips = counted?.get(MapLevel.ZIPS).orEmpty().filter { it.stateId in near }
        val withZips = zips.mapTo(mutableSetOf()) { it.stateId } + setOfNotNull(state.zip?.stateId)
        return MapDrawing(
            counties = if (state.level == MapLevel.STATES) emptySet() else near,
            // Only counted ZIPs are drawn, so a state without any needs no file.
            zips = if (state.level == MapLevel.ZIPS) withZips.intersect(near) else emptySet(),
            areas = counted?.get(state.level).orEmpty().filter { view.meets(it.box) }, zipIds = zips.map { it.id } + listOfNotNull(state.zip?.id),
            selected = state.zip?.id ?: state.focus?.id.orEmpty())
    }

    fun area(level: MapLevel, id: String): MapArea? = places.area(level, id)

    companion object { const val MIN_ZOOM = 1.0; const val MAX_ZOOM = 14.0 }
}

/** What the map draws over the base map. */
data class MapDrawing(val counties: Set<String>, val zips: Set<String>, val areas: List<MapArea>,
    val zipIds: List<String>, val selected: String,
    /** Public addresses, for the map of places. That map draws nothing else. */
    val pins: List<MapPin>? = null)
