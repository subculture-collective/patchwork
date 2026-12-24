package org.example.patchwork.shell.discovery

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.listing.Listing
import org.example.patchwork.shell.listing.listing

/** One place at a shared address. Its [listing] is read when the address is opened. */
data class PlaceAtAddress(val name: PlaceName, val listing: Listing? = null, val failed: Boolean = false)
data class OpenAddress(val cell: PlaceCell, val places: List<PlaceAtAddress>)

data class PlaceMapState(val found: PlaceMap? = null, val failed: Boolean = false, val address: OpenAddress? = null)

/**
 * The map of public places. It shows only the server's last answer: a failed read, another search or leaving
 * the map removes the pins, so an address that lost its approval does not stay on screen.
 */
class PlaceMapViewModel @JvmOverloads constructor(application: Application, private val api: String = BuildConfig.API_BASE_URL,
    web: String = BuildConfig.WEB_ORIGIN) : RequestMapViewModel(application, api, web) {
    /** Addresses lie closer together than ZIP areas. As far as the web map goes. */
    override val maxZoom = 18.0
    var places by mutableStateOf(PlaceMapState())
        private set
    private var query: DiscoveryQuery? = null
    private var reading: Job? = null
    private var opening: Job? = null
    private var visible = false
    /** A new search is being looked up, so the view may still belong to the last one. */
    private var placing = false

    override fun open(next: DiscoveryQuery) {
        findFiles()
        val asked = next.copy(page = 1, savedCenter = next.savedCenter?.takeIf { it.fromMap })
        val last = query
        if (asked == last) return
        query = asked
        forget()
        placing = true
        viewModelScope.launch {
            val moved = asked.postalCode != last?.postalCode || asked.countyId != last.countyId
            val box = if (moved) withContext(Dispatchers.Default) { runCatching { geography.searched(asked) }.getOrNull() } else null
            if (query != asked) return@launch
            placing = false
            if (box != null) go(MapMove(box, 0.0)) else read()
        }
    }

    /** The map is on screen, so its pins are read again. */
    fun shown() { visible = true; read() }
    fun hidden() { visible = false; forget() }

    private fun forget() {
        reading?.cancel()
        opening?.cancel()
        places = PlaceMapState()
    }

    /** The places in the view on screen. While the map still has to move, that is the wrong view. */
    private fun read() {
        reading?.cancel()
        val asked = query ?: return
        val view = state.view ?: return
        if (!visible || placing || (state.move != null && !state.unavailable)) return
        reading = viewModelScope.launch {
            // The map reports every stop of a gesture.
            delay(200)
            val found = withContext(Dispatchers.IO) { runCatching { repository.placeMap(asked, view).named() } }.getOrNull()
            val address = places.address?.takeIf { open -> found?.cells.orEmpty().any { it == open.cell } }
            if (address == null) opening?.cancel()
            places = PlaceMapState(found, failed = found == null, address = address)
        }
    }

    private val counties by lazy { geography.countyIds().map { geography.selected("", it)!! }.toList() }
    private fun PlaceMap.named() = copy(cells = cells.map { cell ->
        if (cell.members.isNotEmpty()) return@map cell
        val at = GeoPoint(cell.latitude, cell.longitude)
        cell.copy(near = counties.minBy { kilometersBetween(at, it.latitude, it.longitude) }.label)
    })

    /** Without a drawn map the same buttons move an area nobody sees, and its places are listed. */
    private fun go(move: MapMove) {
        state = state.copy(move = move, view = if (state.unavailable) move.box else state.view)
        if (state.unavailable) read()
    }

    override fun moved(camera: MapCamera, view: MapBox) {
        val same = view == state.view && places.found != null
        super.moved(camera, view)
        if (!same) read()
    }

    override fun arrived(move: MapMove) {
        super.arrived(move)
        read()
    }

    override fun unavailable() {
        val view = state.move?.box ?: state.view ?: CONTIGUOUS_STATES
        super.unavailable()
        state = state.copy(view = view)
        read()
    }

    override fun retry() {
        super.retry()
        if (places.failed) read()
    }

    fun everywhere() = go(MapMove(CONTIGUOUS_STATES, 0.0))

    /** Several addresses that the closest view still shows as one circle. */
    fun tooClose(cell: PlaceCell) = cell.members.isEmpty() &&
        if (state.unavailable) state.view?.gridZoom == 20 else (state.camera?.zoom ?: 0.0) >= maxZoom - 0.1

    fun closer(cell: PlaceCell) = go(MapMove(cell.box.roomy(), ((state.camera?.zoom ?: 0.0) + 1).coerceAtMost(maxZoom)))

    /** Reads every named place at the address again, for its current source and its approval. */
    fun openAddress(cell: PlaceCell) {
        val dataset = query?.dataset ?: return
        opening?.cancel()
        places = places.copy(address = OpenAddress(cell, cell.members.map { PlaceAtAddress(it) }))
        opening = viewModelScope.launch {
            val client = PublicApi(api)
            cell.members.chunked(4).forEach { few ->
                val read = few.map { member -> async(Dispatchers.IO) { member to runCatching { client.listing(member.uri, dataset) } } }.awaitAll().toMap()
                val open = places.address?.takeIf { it.cell == cell } ?: return@launch
                places = places.copy(address = open.copy(places = open.places.mapNotNull { place ->
                    val answer = read[place.name] ?: return@mapNotNull place
                    // A place the server no longer lists is not at this address either.
                    if ((answer.exceptionOrNull() as? DiscoveryFailure)?.code == "NOT_FOUND") null
                    else place.copy(listing = answer.getOrNull(), failed = answer.isFailure)
                }))
            }
        }
    }
    fun closeAddress() { opening?.cancel(); places = places.copy(address = null) }

    fun pins() = MapDrawing(emptySet(), emptySet(), emptyList(), emptyList(), "",
        places.found?.cells.orEmpty().map { MapPin(it.id, it.latitude, it.longitude, it.count) })
}
