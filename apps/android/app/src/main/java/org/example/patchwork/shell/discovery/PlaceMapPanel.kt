package org.example.patchwork.shell.discovery

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import okhttp3.HttpUrl
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.Listing
import org.example.patchwork.shell.ui.displayDate

private const val SHOWN_PLACES = 20
private const val MAP_LIMIT_MILLIS = 20_000L

/** The public places of the list's own query on the map. [open] shows one place's listing. */
@Composable
internal fun PlacesOnMap(list: DiscoveryState, load: (DiscoveryQuery) -> Unit, showList: () -> Unit, open: (String) -> Unit,
    model: PlaceMapViewModel = viewModel(), limitMillis: Long = MAP_LIMIT_MILLIS) {
    val query = list.query
    val state = model.state
    LaunchedEffect(query) { model.open(query) }
    // Also when the app comes back to the screen: an approval may have ended in between.
    LifecycleStartEffect(model) { model.shown(); onStopOrDispose { model.hidden() } }
    val choose = { cell: PlaceCell ->
        when {
            cell.count == 1 -> open(cell.members.single().uri)
            cell.members.isNotEmpty() -> model.openAddress(cell)
            !model.tooClose(cell) -> model.closer(cell)
        }
    }
    val events = object : RequestMapEvents {
        override fun drawn() = model.drawn()
        override fun unavailable() = model.unavailable()
        override fun read(file: HttpUrl, read: Boolean) = model.read(file, read)
        override fun moved(camera: MapCamera, view: MapBox) = model.moved(camera, view)
        override fun arrived(move: MapMove) = model.arrived(move)
        override fun pinChosen(id: String) { model.places.found?.cells?.find { it.id == id }?.let(choose) }
    }
    val area = state.view?.takeIf { state.move == null || state.unavailable }?.let { searchArea(query, it) }
    PlaceMapPanel(state, model.places, list.hidesPoint, !list.busy, model::tooClose, choose, model::closeAddress, open,
        area?.let { { load(it); showList() } }, model::everywhere, model::zoom, model::retry) { files, description ->
        val pins = remember(model.places.found) { model.pins() }
        key(state.attempt) {
            DisposableEffect(Unit) { onDispose { model.closed() } }
            RequestMapView(files, state.camera, state.move, pins, state.drawn, description, limitMillis, events,
                Modifier.fillMaxWidth().height(320.dp).testTag("map.view"), model.maxZoom)
        }
    }
}

/** [searchArea] is null while the map shows more than one search can cover. */
@Composable
internal fun PlaceMapPanel(state: RequestMapState, places: PlaceMapState, nearby: Boolean, enabled: Boolean,
    tooClose: (PlaceCell) -> Boolean, choose: (PlaceCell) -> Unit, closeAddress: () -> Unit, open: (String) -> Unit,
    searchArea: (() -> Unit)?, everywhere: () -> Unit, zoom: (Double) -> Unit, retry: () -> Unit,
    map: @Composable (MapFiles, String) -> Unit) {
    val found = places.found
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (nearby) Text(stringResource(R.string.map_not_nearby), Modifier.testTag("map.notNearby"))
        MapWindow(state, stringResource(R.string.places_description, if (found == null) "" else mappedLabel(found)), zoom, map)
        MapProblems(state, places.failed, retry) { Text(stringResource(R.string.places_failed), Modifier.testTag("places.failed")) }
        OutlinedButton(onClick = searchArea ?: {}, enabled = enabled && searchArea != null, modifier = Modifier.testTag("places.search")) {
            Text(stringResource(R.string.places_search_area))
        }
        if (searchArea == null && state.view != null) Text(stringResource(R.string.places_search_closer), Modifier.testTag("places.search.closer"))
        TextButton(onClick = everywhere, modifier = Modifier.testTag("places.all")) { Text(stringResource(R.string.places_all)) }
        if (places.address != null) AddressList(places.address, closeAddress, open)
        else if (found != null) PlaceList(found, enabled, tooClose, choose)
        else if (!places.failed) Text(stringResource(R.string.places_loading), Modifier.testTag("places.loading"))
    }
}

@Composable
private fun mappedLabel(found: PlaceMap) = pluralStringResource(R.plurals.places_mapped, found.mapped, found.mapped)

/** Every circle on the map as a button, so that nobody needs the map to open one. */
@Composable
private fun PlaceList(found: PlaceMap, enabled: Boolean, tooClose: (PlaceCell) -> Boolean, choose: (PlaceCell) -> Unit) {
    Text(mappedLabel(found), Modifier.testTag("places.mapped").semantics { heading(); liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium)
    val others = found.total - found.mapped
    if (others > 0) Text(pluralStringResource(R.plurals.places_others, others, others), Modifier.testTag("places.others"))
    var shown by remember(found) { mutableIntStateOf(SHOWN_PLACES) }
    found.cells.take(shown).forEach { cell ->
        val tag = Modifier.testTag("places.at.${cell.id}")
        if (tooClose(cell)) Text(pluralStringResource(R.plurals.places_too_close, cell.count, cell.count), tag)
        else TextButton(onClick = { choose(cell) }, enabled = enabled, modifier = tag) {
            Text(when {
                cell.count == 1 -> cell.members.single().name
                cell.members.isNotEmpty() -> pluralStringResource(R.plurals.places_same_address, cell.count, cell.count, cell.members.first().name)
                else -> pluralStringResource(R.plurals.places_group, cell.count, cell.count, cell.near)
            })
        }
    }
    if (found.cells.size > shown) OutlinedButton(onClick = { shown += SHOWN_PLACES }, modifier = Modifier.testTag("places.more")) {
        Text(stringResource(R.string.places_more))
    }
}

@Composable
private fun AddressList(address: OpenAddress, close: () -> Unit, open: (String) -> Unit) {
    val count = address.cell.count
    Text(pluralStringResource(R.plurals.places_at_address, count, count),
        Modifier.testTag("places.address").semantics { heading(); liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium)
    TextButton(onClick = close, modifier = Modifier.testTag("places.address.close")) { Text(stringResource(R.string.places_back)) }
    address.places.forEach { place ->
        OutlinedCard(onClick = { open(place.name.uri) }, modifier = Modifier.fillMaxWidth().testTag("places.member.${place.name.uri}")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(place.listing?.name ?: place.name.name, style = MaterialTheme.typography.titleMedium)
                place.listing?.let { Evidence(it) }
                if (place.failed) Text(stringResource(R.string.places_member_failed))
                else if (place.listing == null) Text(stringResource(R.string.listing_loading))
            }
        }
    }
    if (count > address.cell.members.size) Text(stringResource(R.string.places_more_at_address), Modifier.testTag("places.address.more"))
}

/** The listing screen's lines about where a place comes from and who confirmed it. */
@Composable
private fun Evidence(listing: Listing) {
    val source = listing.source
    if (listing.origin == "synthetic") {
        Text(stringResource(R.string.listing_demo))
        return
    }
    listing.address?.let { address ->
        Text(address.street)
        address.lastChecked?.let { Text(stringResource(R.string.listing_last_checked, displayDate(it, utcDay = true))) }
    }
    source?.providerConfirmedAt?.takeIf { it.isNotEmpty() }?.let { Text(stringResource(R.string.listing_confirmed, displayDate(it))) }
    Text(if (source != null) stringResource(R.string.listing_source, source.name, displayDate(source.retrievedAt, utcDay = true))
        else stringResource(when (listing.origin) {
            "sourced-public" -> R.string.discovery_sourced
            "visitor-created", "member-created" -> R.string.discovery_member
            else -> R.string.discovery_origin_unknown
        }))
}
