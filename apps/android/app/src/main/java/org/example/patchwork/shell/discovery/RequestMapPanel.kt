package org.example.patchwork.shell.discovery

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import okhttp3.HttpUrl
import org.example.patchwork.shell.R

private val levelNames = mapOf(MapLevel.STATES to R.string.map_states, MapLevel.COUNTIES to R.string.map_counties,
    MapLevel.ZIPS to R.string.map_zips)
private const val SHOWN_AREAS = 20
private const val MAP_LIMIT_MILLIS = 20_000L

/** The map of the list's own query. Choosing an area changes that query and goes back to the list. */
@Composable
internal fun RequestMap(list: DiscoveryState, load: (DiscoveryQuery) -> Unit, showList: () -> Unit,
    model: RequestMapViewModel = viewModel(), limitMillis: Long = MAP_LIMIT_MILLIS) {
    val query = list.query
    val state = model.state
    LaunchedEffect(query) { model.open(query) }
    // Naming an area replaces the phone's position or a saved search's point, as typing a ZIP does.
    val area = { zip: String, county: String -> load(query.copy(postalCode = zip, countyId = county, savedCenter = null, radiusKm = 0, page = 1)) }
    val choose = { chosen: MapArea ->
        if (chosen.level == MapLevel.ZIPS) { area(chosen.id, ""); showList() } else {
            // Another state or county is not inside the ZIP that filters the list.
            if (query.postalCode.isNotEmpty()) area("", "")
            model.focus(chosen)
        }
    }
    val level = { level: MapLevel ->
        if (query.postalCode.isNotEmpty()) area("", "")
        model.level(level)
    }
    val events = object : RequestMapEvents {
        override fun drawn() = model.drawn()
        override fun unavailable() = model.unavailable()
        override fun read(file: HttpUrl, read: Boolean) = model.read(file, read)
        override fun moved(camera: MapCamera, view: MapBox) = model.moved(camera, view)
        override fun arrived(move: MapMove) = model.arrived(move)
        override fun chosen(level: MapLevel, id: String) { model.area(level, id)?.let(choose) }
    }
    RequestMapPanel(state, query.kind, list.hidesPoint, !list.busy, level, model::zoom, choose,
        { area("", it.id); showList() }, model::retry) { files, description ->
        val drawing = remember(state.view, state.move, state.level, state.areas, state.zip, state.focus) { model.drawing() }
        key(state.attempt) {
            DisposableEffect(Unit) { onDispose { model.closed() } }
            RequestMapView(files, state.camera, state.move, drawing, state.drawn, description, limitMillis, events,
                Modifier.fillMaxWidth().height(320.dp).testTag("map.view"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RequestMapPanel(state: RequestMapState, kind: DiscoveryKind, nearby: Boolean, enabled: Boolean,
    level: (MapLevel) -> Unit, zoom: (Double) -> Unit, choose: (MapArea) -> Unit, near: (MapArea) -> Unit, retry: () -> Unit,
    map: @Composable (MapFiles, String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (nearby) Text(stringResource(R.string.map_not_nearby), Modifier.testTag("map.notNearby"))
        Text(stringResource(R.string.map_levels), style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MapLevel.entries.forEach { entry ->
                FilterChip(selected = state.level == entry, onClick = { level(entry) }, enabled = enabled,
                    label = { Text(stringResource(levelNames.getValue(entry))) },
                    modifier = Modifier.testTag("map.level.${entry.name.lowercase()}"))
            }
        }
        val areas = state.listed
        MapWindow(state, mapDescription(state.level, areas, kind), zoom, map)
        MapProblems(state, state.countsFailed, retry) {
            Text(stringResource(R.string.map_counts_failed), Modifier.testTag("map.countsFailed"))
        }
        AreaList(state, areas, kind, enabled, choose, near)
    }
}

/** The drawn map with its credit and zoom buttons, or why there is none. */
@Composable
internal fun MapWindow(state: RequestMapState, description: String, zoom: (Double) -> Unit, map: @Composable (MapFiles, String) -> Unit) {
    if (state.unavailable) {
        Text(stringResource(R.string.map_unavailable), Modifier.testTag("map.unavailable")
            .semantics { liveRegion = LiveRegionMode.Polite })
        return
    }
    if (state.files != null) {
        map(state.files, description)
        val links = LocalUriHandler.current
        TextButton(onClick = { runCatching { links.openUri("https://www.openstreetmap.org/copyright") } },
            modifier = Modifier.testTag("map.credit")) {
            Text(stringResource(R.string.map_credit), style = MaterialTheme.typography.bodySmall,
                textDecoration = TextDecoration.Underline)
        }
    }
    if (!state.drawn) Text(stringResource(R.string.map_loading), Modifier.testTag("map.loading"))
    if (state.files == null) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { zoom(1.0) }, modifier = Modifier.weight(1f).testTag("map.zoomIn")) {
            Text(stringResource(R.string.map_zoom_in))
        }
        OutlinedButton(onClick = { zoom(-1.0) }, modifier = Modifier.weight(1f).testTag("map.zoomOut")) {
            Text(stringResource(R.string.map_zoom_out))
        }
    }
}

/** What could not be read, with one button to try all of it again. [answer] is said when [answerFailed]. */
@Composable
internal fun MapProblems(state: RequestMapState, answerFailed: Boolean, retry: () -> Unit, answer: @Composable () -> Unit) {
    if (state.tilesFailed) Text(stringResource(R.string.map_tiles_failed), Modifier.testTag("map.tilesFailed"))
    if (state.boundariesFailed) Text(stringResource(R.string.map_boundaries_failed), Modifier.testTag("map.boundariesFailed"))
    if (answerFailed) answer()
    if (state.unavailable || state.tilesFailed || state.boundariesFailed || answerFailed) {
        OutlinedButton(onClick = retry, modifier = Modifier.testTag("map.retry")) { Text(stringResource(R.string.map_retry)) }
    }
}

/** Every area the map can show, as buttons, so that nobody needs the map to choose one. */
@Composable
private fun AreaList(state: RequestMapState, areas: List<MapArea>, kind: DiscoveryKind, enabled: Boolean,
    choose: (MapArea) -> Unit, near: (MapArea) -> Unit) {
    val focus = state.focus
    Text(when (state.level) {
        MapLevel.STATES -> stringResource(R.string.map_by_state)
        MapLevel.COUNTIES -> if (focus == null) stringResource(R.string.map_by_county)
            // A county's label ends with its state.
            else stringResource(R.string.map_counties_in, focus.label.substringAfterLast(", "))
        MapLevel.ZIPS -> if (focus == null) stringResource(R.string.map_by_zip) else stringResource(R.string.map_zips_in, focus.label)
    }, Modifier.testTag("map.heading").semantics { heading(); liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium)
    val counts = state.areas
    if (counts == null) {
        if (!state.countsFailed) Text(stringResource(R.string.map_counts_loading), Modifier.testTag("map.countsLoading"))
        return
    }
    Text(pluralStringResource(R.plurals.map_total, counts.total, counts.total), Modifier.testTag("map.total"))
    state.focus?.takeIf { it.level == MapLevel.COUNTIES && state.level == MapLevel.ZIPS }?.let { county ->
        OutlinedButton(onClick = { near(county) }, enabled = enabled, modifier = Modifier.testTag("map.county")) {
            Text(stringResource(R.string.map_near_county, county.label))
        }
    }
    if (areas.isEmpty()) Text(stringResource(R.string.map_no_areas), Modifier.testTag("map.empty"))
    var shown by remember(state.level, state.focus) { mutableIntStateOf(SHOWN_AREAS) }
    areas.take(shown).forEach { area ->
        TextButton(onClick = { choose(area) }, enabled = enabled, modifier = Modifier.testTag("map.area.${area.id}")) {
            Text(countLabel(area, kind))
        }
    }
    if (areas.size > shown) OutlinedButton(onClick = { shown += SHOWN_AREAS }, modifier = Modifier.testTag("map.more")) {
        Text(stringResource(R.string.map_more))
    }
    val unplaced = counts.total - counts.located
    if (unplaced > 0) Text(pluralStringResource(R.plurals.map_without_area, unplaced, unplaced), Modifier.testTag("map.withoutArea"))
    if (state.level == MapLevel.ZIPS && counts.countyOnly > 0) Text(pluralStringResource(R.plurals.map_county_only, counts.countyOnly,
        counts.countyOnly), Modifier.testTag("map.countyOnly"))
    if (counts.truncated) Text(stringResource(R.string.map_truncated), Modifier.testTag("map.truncated"))
}

@Composable
private fun countLabel(area: MapArea, kind: DiscoveryKind) = pluralStringResource(when (kind) {
    DiscoveryKind.REQUESTS -> R.plurals.map_requests; DiscoveryKind.OFFERS -> R.plurals.map_offers; else -> R.plurals.map_posts
}, area.count, area.count, area.label)

/** What TalkBack says for the map: the level on screen and the places with the most in it. */
@Composable
private fun mapDescription(level: MapLevel, areas: List<MapArea>, kind: DiscoveryKind): String {
    val name = stringResource(levelNames.getValue(level))
    if (areas.isEmpty()) return stringResource(R.string.map_description_empty, name)
    return stringResource(R.string.map_description, name, areas.take(3).map { countLabel(it, kind) }.joinToString("; "))
}
