package org.example.patchwork.shell.discovery

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.AssetManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.listing.ListingScreen
import org.example.patchwork.shell.listing.ListingTarget
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.offers.RespondEntry
import org.example.patchwork.shell.organizations.OrganizationProfile
import org.example.patchwork.shell.organizations.OrganizationProfileInfo
import org.example.patchwork.shell.ownlistings.AddListing
import org.example.patchwork.shell.posting.PostingDraft
import org.example.patchwork.shell.safety.RecordSafety
import org.example.patchwork.shell.saved.SaveSearch
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.displayTime
import org.json.JSONObject

data class DiscoveryState(val query: DiscoveryQuery = DiscoveryQuery(), val result: DiscoveryResult? = null,
    val selected: PublicCard? = null, val code: String? = null, val busy: Boolean = false, val detailFresh: Boolean = false,
    val linked: String? = null,
    /** A request or offer that a link leads to, until it has loaded. */
    val post: String? = null,
    /** The phone's position while the person is searching by it. Memory only: it is never saved or restored. */
    val position: GeoPoint? = null, val locating: Boolean = false, val problem: LocationProblem? = null) {
    /** The list was asked for around a point that may be where someone is. The map leaves that point out. */
    val hidesPoint get() = position != null || query.savedCenter?.fromMap == false
    /** The public resource on screen: one picked from the list, or one an organization links to. */
    val listing: ListingTarget? get() = linked?.let { ListingTarget(it, query.dataset) }
        ?: selected?.takeIf { query.kind == DiscoveryKind.RESOURCES }?.let { ListingTarget(it.id, query.dataset, it, query.postalCode) }
}

/** The public geography packaged with the app. Reading it blocks, so call it off the UI thread. */
internal fun bundledGeography(assets: AssetManager): PublicGeography {
    fun asset(name: String) = assets.open(name).bufferedReader().use { JSONObject(it.readText()) }
    return PublicGeography(asset("postal-index.json"), asset("county-index.json"), asset("geography-names.json"))
}

/** The public reads and their cache, for this screen and the home screen. */
internal fun publicRepository(context: Context, geography: PublicGeography,
    api: String = BuildConfig.API_BASE_URL) = PublicDiscoveryRepository(api, geography, PublicDiscoveryCache(File(context.cacheDir, "public-discovery-v1")))

class DiscoveryViewModel @JvmOverloads constructor(application: Application,
    initial: DiscoveryQuery = defaultQuery(DiscoveryKind.REQUESTS)) : AndroidViewModel(application) {
    private val repository by lazy { publicRepository(application, bundledGeography(application.assets)) }
    var state by mutableStateOf(DiscoveryState())
        private set
    /** The home screen asked for the map. The panel turns to it once. */
    var mapFirst by mutableStateOf(false)
    private var generation = 0
    private var locating: Job? = null
    init { load(initial) }

    /** A ZIP, a county or a saved search's area replaces the phone's position, which is then forgotten. */
    fun load(query: DiscoveryQuery) {
        stopLocating()
        val position = state.position.takeIf {
            query.postalCode.isEmpty() && query.countyId.isEmpty() && query.savedCenter == null
        }
        val ticket = ++generation
        state = DiscoveryState(query, busy = true, position = position)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.load(query, position) } }
            if (ticket != generation) return@launch
            val opened = DiscoveryState(query, selected = state.selected, linked = state.linked, position = position)
            state = result.fold({ opened.copy(result = it) }, {
                opened.copy(code = (it as? DiscoveryFailure)?.code ?: "REQUEST_FAILED")
            })
        }
    }

    /** The home screen's links: the results for [query], with [card] already open. */
    fun show(query: DiscoveryQuery, card: PublicCard? = null, map: Boolean = false) {
        mapFirst = map
        load(query)
        state = state.copy(selected = card)
    }

    /** Finds the phone, then runs [query] around it. Call only once location permission is granted. */
    fun locate(query: DiscoveryQuery) {
        stopLocating()
        state = state.copy(locating = true, problem = null)
        locating = viewModelScope.launch {
            try {
                state = state.copy(position = approximatePosition(getApplication()))
                load(query.copy(postalCode = "", countyId = "", savedCenter = null, page = 1))
            } catch (failure: LocationFailure) {
                state = state.copy(locating = false, problem = failure.problem)
            }
        }
    }
    fun refused(problem: LocationProblem) { state = state.copy(problem = problem) }
    fun clearArea() {
        state = state.copy(position = null)
        load(state.query.copy(postalCode = "", countyId = "", savedCenter = null, radiusKm = 0, page = 1))
    }
    private fun stopLocating() {
        locating?.cancel()
        locating = null
        state = state.copy(locating = false)
    }

    fun select(card: PublicCard) {
        stopLocating()
        val ticket = ++generation
        val organization = state.query.kind == DiscoveryKind.ORGANIZATIONS
        state = state.copy(selected = card, code = null, busy = organization, detailFresh = false)
        if (!organization) return
        detail(ticket) { repository.organization(card.id) }
    }
    fun resource(uri: String) {
        stopLocating()
        // Another link was still waiting for its request: the list takes its place behind this listing.
        if (state.post != null) load(state.query)
        state = state.copy(linked = uri)
    }

    /** A link to one request or offer: reads the post, then shows it as if it was picked from the list. */
    fun post(uri: String) {
        stopLocating()
        val ticket = ++generation
        state = DiscoveryState(defaultQuery(DiscoveryKind.POSTS), post = uri, busy = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.post(uri) } }
            if (ticket != generation) return@launch
            result.fold({ show(state.query, it) }, {
                state = state.copy(busy = false, code = (it as? DiscoveryFailure)?.code ?: "REQUEST_FAILED")
            })
        }
    }
    private fun detail(ticket: Int, fetch: () -> PublicCard) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { fetch() } }
            if (ticket != generation) return@launch
            state = result.fold({ state.copy(selected = it, busy = false, detailFresh = true) }, {
                state.copy(code = "DETAIL_UNAVAILABLE", busy = false)
            })
        }
    }
    fun back() {
        if (state.linked != null) state = state.copy(linked = null)
        else if (state.post != null) load(state.query)
        // Opened from the home screen before the list arrived: its load, or its failure, stays.
        else if (state.result == null) state = state.copy(selected = null)
        else { ++generation; state = state.copy(selected = null, busy = false, code = null, detailFresh = false) }
    }
}

@Composable
fun NativeDiscoveryPanel(ask: (PostingDraft) -> Unit, model: DiscoveryViewModel = viewModel()) {
    androidx.activity.compose.BackHandler(enabled = model.state.selected != null || model.state.linked != null ||
        model.state.post != null) { model.back() }
    val links = LocalMemberLinks.current
    LaunchedEffect(links.target) {
        when (val target = links.target) {
            is LinkTarget.Listing -> model.resource(target.uri)
            is LinkTarget.Request -> model.post(target.uri)
            else -> return@LaunchedEffect
        }
        links.arrived()
    }
    val context = LocalContext.current
    var asked by remember { mutableStateOf<DiscoveryQuery?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.locate(asked ?: model.state.query)
        else model.refused(if (context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) == true)
            LocationProblem.DENIED else LocationProblem.BLOCKED)
    }
    // Android asks only here, after the person presses the button.
    val near = { query: DiscoveryQuery ->
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) model.locate(query)
        else { asked = query; permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION) }
    }
    DiscoveryPanel(model.state, model::load, model::select, model::back, model::resource, near, model::clearArea,
        links.openPost, { SaveSearch(model.state) },
        { showList ->
            if (model.state.query.kind.isPosts) RequestMap(model.state, model::load, showList)
            else PlacesOnMap(model.state, model::load, showList, model::resource)
        }, model.mapFirst, { model.mapFirst = false }, model::post,
        { AddListing(it.postalCode, it.countyId) }) { ListingScreen(it, ask) }
}

private fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun DiscoveryPanel(state: DiscoveryState, load: (DiscoveryQuery) -> Unit, select: (PublicCard) -> Unit,
    back: () -> Unit, resource: (String) -> Unit, near: (DiscoveryQuery) -> Unit = {}, clearArea: () -> Unit = {},
    respond: (String) -> Unit = {}, saveSearch: @Composable () -> Unit = {},
    map: (@Composable (showList: () -> Unit) -> Unit)? = null, mapFirst: Boolean = false, mapTurned: () -> Unit = {}, post: (String) -> Unit = {},
    addListing: @Composable (DiscoveryQuery) -> Unit = {}, listing: @Composable (ListingTarget) -> Unit = {}) {
    var mapChosen by rememberSaveable { mutableStateOf(false) }
    // An area was chosen on the map, so the page goes to its results below the filters.
    var toResults by remember { mutableStateOf(false) }
    val results = remember { BringIntoViewRequester() }
    LaunchedEffect(mapFirst) { if (mapFirst) { mapChosen = true; mapTurned() } }
    if (state.post != null) {
        TextButton(onClick = back, modifier = Modifier.testTag("discovery.back")) { Text(stringResource(R.string.discovery_back)) }
        if (state.busy) Text(stringResource(R.string.discovery_loading), Modifier.testTag("discovery.loading"))
        state.code?.let {
            Text(stringResource(if (it == "NOT_FOUND") R.string.links_post_gone else R.string.links_post_failed),
                Modifier.testTag("discovery.error"))
            if (it != "NOT_FOUND") OutlinedButton(onClick = { post(state.post) }, modifier = Modifier.testTag("discovery.post.retry")) {
                Text(stringResource(R.string.links_try_again))
            }
        }
        return
    }
    // A place opened from the map has only its address in the directory.
    if (state.selected != null || state.linked != null) {
        TextButton(onClick = back, modifier = Modifier.testTag("discovery.back")) { Text(stringResource(R.string.discovery_back)) }
        state.listing?.let {
            listing(it)
            return
        }
        if (state.selected == null) return
        state.result?.takeIf { it.stale && !state.detailFresh }?.let { Text(stringResource(R.string.discovery_cached)) }
        if (state.query.kind == DiscoveryKind.ORGANIZATIONS) {
            with(state.selected) { OrganizationProfile(OrganizationProfileInfo(title, summary, origin, sourceUrl, verifiedAt, nonEndorsement)) }
            LinkedResources(state.selected, resource, !state.busy)
        } else {
            PublicCardDetail(state.selected, resource, !state.busy)
            if (state.query.kind.isPosts) RespondEntry(state.selected, respond)
            if (state.query.kind.isPosts || state.query.kind == DiscoveryKind.VOLUNTEERS)
                RecordSafety(state.selected.id, profile = !state.query.kind.isPosts)
        }
        if (state.busy) Text(stringResource(R.string.discovery_loading))
        if (state.code != null) Text(stringResource(R.string.discovery_detail_unavailable), Modifier.testTag("discovery.error"))
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        KindMenu(state.query.kind, state.busy) { load(defaultQuery(it)) }
    }
    ActiveFilters(state.query, !state.busy, load)
    val mapShown = map != null && state.query.kind.usesArea && mapChosen
    if (map != null && state.query.kind.usesArea) {
        ViewSwitch(mapChosen) { mapChosen = it }
        if (mapShown) map { mapChosen = false; toResults = true }
    }
    key(state.query.kind) {
        val applied = state.query
        // Each field starts again when the value behind the results changes, such as when its filter is removed.
        var search by rememberSaveable(applied.search) { mutableStateOf(applied.search) }
        var postal by rememberSaveable(applied.postalCode, state.position != null) { mutableStateOf(applied.postalCode) }
        var county by rememberSaveable(applied.countyId, state.position != null) { mutableStateOf(applied.countyId) }
        var category by rememberSaveable(applied.category) { mutableStateOf(applied.category) }
        var dataset by rememberSaveable(applied.dataset) { mutableStateOf(applied.dataset) }
        var status by rememberSaveable(applied.status) { mutableStateOf(applied.status) }
        var service by rememberSaveable(applied.service) { mutableStateOf(applied.service) }
        var program by rememberSaveable(applied.program) { mutableStateOf(applied.program) }
        var libraries by rememberSaveable(applied.includeLibraries) { mutableStateOf(applied.includeLibraries) }
        var radius by rememberSaveable(applied.radiusKm) { mutableIntStateOf(applied.radiusKm) }
        var urgency by rememberSaveable(applied.urgency) { mutableIntStateOf(applied.urgency) }
        var age by rememberSaveable(applied.maxAgeHours) { mutableIntStateOf(applied.maxAgeHours) }
        val entered = {
            // A saved search's area stays until the person names another one.
            val saved = applied.savedCenter.takeIf { postal.isBlank() && county.isBlank() }
            DiscoveryQuery(applied.kind, search.trim(), postal.trim(), county.trim(), category, dataset, status = status,
                service = service, program = program, includeLibraries = libraries,
                // A distance with no ZIP or position to measure from would show as a filter that does nothing.
                radiusKm = if (state.position != null || saved != null || postal.isNotBlank()) radius else 0,
                urgency = urgency, maxAgeHours = age, savedCenter = saved)
        }
        val resources = applied.kind == DiscoveryKind.RESOURCES
        OutlinedTextField(search, { search = it.take(120) }, enabled = !state.busy, singleLine = true,
            label = { Text(stringResource(R.string.discovery_search)) }, modifier = Modifier.fillMaxWidth().testTag("discovery.search"))
        if (applied.kind.usesArea) {
            Text(stringResource(R.string.discovery_area_help))
            OutlinedTextField(postal, { postal = it }, enabled = !state.busy, singleLine = true,
                label = { Text(stringResource(R.string.discovery_zip)) }, modifier = Modifier.fillMaxWidth().testTag("discovery.zip"))
            OutlinedTextField(county, { county = it }, enabled = !state.busy, singleLine = true,
                label = { Text(stringResource(R.string.discovery_county)) }, modifier = Modifier.fillMaxWidth().testTag("discovery.county"))
            PositionControls(state, { near(entered()) }, clearArea)
            if (resources) {
                ChoiceMenu(service, listOf("") + resourceServices, { stringResource(serviceLabels.getValue(it)) },
                    !state.busy, "discovery.service") { service = it }
                ChoiceMenu(program, listOf("") + resourcePrograms, { stringResource(programLabels.getValue(it)) },
                    !state.busy, "discovery.program") { program = it }
                if (program.isNotEmpty()) Text(stringResource(R.string.discovery_program_help))
            }
            ChoiceMenu(category, listOf("") + if (resources) directoryCategories else aidCategories,
                { stringResource(categoryLabels.getValue(it)) }, !state.busy, "discovery.category") { category = it }
            if (resources) {
                CheckRow(stringResource(R.string.discovery_include_libraries), libraries, "discovery.libraries", !state.busy) { libraries = it }
                // A county has its own size; a ZIP or a position reaches as far as the person says.
                if (state.position != null || applied.savedCenter != null || applied.postalCode.isNotEmpty()) ChoiceMenu(
                    if (radius == 0) DEFAULT_DISTANCE_KM else radius, distanceChoicesKm, { distanceChoiceLabel(it) },
                    !state.busy, "discovery.radius") { radius = if (it == DEFAULT_DISTANCE_KM) 0 else it }
            }
            if (applied.kind.isPosts) {
                ChoiceMenu(urgency, (0..5).toList(), {
                    if (it == 0) stringResource(R.string.discovery_any_urgency) else stringResource(R.string.discovery_urgency_at_least, it)
                }, !state.busy, "discovery.urgency") { urgency = it }
                ChoiceMenu(age, ageLabels.keys.toList(), { stringResource(ageLabels.getValue(it)) }, !state.busy, "discovery.age") { age = it }
            }
        }
        if (applied.kind != DiscoveryKind.ORGANIZATIONS) {
            val statuses = when (applied.kind) {
                DiscoveryKind.RESOURCES -> listOf("", "unverified", "community-verified", "partner-verified")
                DiscoveryKind.VOLUNTEERS -> listOf("", "immediate", "within-24h", "scheduled", "unavailable")
                else -> listOf("", "open", "in-progress", "resolved", "closed")
            }
            ChoiceMenu(status, statuses, { stringResource(if (it.isEmpty()) R.string.discovery_all_statuses else statusLabels.getValue(it)) },
                !state.busy, "discovery.status") { status = it }
        }
        ChoiceMenu(dataset, listOf("all", "community", "demo"), { datasetLabel(it) }, !state.busy, "discovery.dataset") { dataset = it }
        Button(enabled = !state.busy, onClick = { load(entered()) }, modifier = Modifier.testTag("discovery.apply")) {
            Text(stringResource(R.string.discovery_find))
        }
    }
    if (state.query.kind == DiscoveryKind.RESOURCES) addListing(state.query)
    if (state.busy) {
        Text(stringResource(R.string.discovery_loading), Modifier.testTag("discovery.loading"))
        return
    }
    LaunchedEffect(toResults) { if (toResults) { withFrameNanos {}; results.bringIntoView(); toResults = false } }
    state.code?.let {
        Text(stringResource(when (it) { "INVALID_QUERY" -> R.string.discovery_invalid_query
            "MAINTENANCE" -> R.string.discovery_maintenance; else -> R.string.discovery_failed }), Modifier.testTag("discovery.error"))
    }
    if (mapShown) return
    state.result?.let { result ->
        if (result.stale) Text(stringResource(if (result.code == "MAINTENANCE") R.string.discovery_maintenance_cached else R.string.discovery_cached),
            Modifier.testTag("discovery.stale"))
        val time = displayTime(result.value.fetchedAt.toString())
        Text(stringResource(R.string.discovery_fetched, time), Modifier.bringIntoViewRequester(results))
        if (result.value.projectedAt.isNotEmpty()) Text(stringResource(R.string.discovery_projected, displayTime(result.value.projectedAt)))
        // The web app saves searches for public resources only.
        if (state.query.kind == DiscoveryKind.RESOURCES && state.code == null) saveSearch()
        if (result.value.cards.isEmpty()) Text(stringResource(R.string.discovery_empty), Modifier.testTag("discovery.empty"))
        result.value.cards.forEach { card ->
            OutlinedCard(onClick = { select(card) }, modifier = Modifier.fillMaxWidth().testTag("discovery.card")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(card.title, style = MaterialTheme.typography.titleMedium)
                    Provenance(card)
                    if (state.query.kind == DiscoveryKind.POSTS) Text(stringResource(postTypeLabel(card.postType)))
                    card.distanceKm?.let { ResultDistance(it, state) }
                    if (card.summary.isNotEmpty()) Text(card.summary, maxLines = 3)
                    Text(stringResource(R.string.discovery_details))
                }
            }
        }
        // In a plain row, large text leaves no room for the second button.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = state.query.page > 1, onClick = { load(state.query.copy(page = state.query.page - 1)) },
                modifier = Modifier.testTag("discovery.previous")) { Text(stringResource(R.string.discovery_previous)) }
            TextButton(enabled = result.value.hasNext, onClick = { load(state.query.copy(page = state.query.page + 1)) },
                modifier = Modifier.testTag("discovery.next")) { Text(stringResource(R.string.discovery_next)) }
        }
        Text(stringResource(R.string.discovery_page, result.value.page, result.value.total))
    }
}

/** The same requests as a list or on a map. Filters and the chosen area stay when it changes. */
@Composable
private fun ViewSwitch(map: Boolean, select: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(false to R.string.map_list_view, true to R.string.map_view).forEachIndexed { index, (value, label) ->
            SegmentedButton(selected = map == value, onClick = { select(value) }, shape = SegmentedButtonDefaults.itemShape(index, 2),
                modifier = Modifier.testTag(if (value) "discovery.map" else "discovery.list")) { Text(stringResource(label)) }
        }
    }
}

private fun postTypeLabel(postType: String) = when (postType) {
    "request" -> R.string.discovery_requests; "offer" -> R.string.discovery_offers; else -> R.string.discovery_type_unknown
}

@Composable
private fun KindMenu(kind: DiscoveryKind, busy: Boolean, select: (DiscoveryKind) -> Unit) {
    ChoiceMenu(kind, DiscoveryKind.entries, { stringResource(kindLabels.getValue(it)) }, !busy, "discovery.kind", select)
}

@Composable
private fun Provenance(card: PublicCard) {
    Text(stringResource(when (card.origin) {
        "synthetic" -> R.string.discovery_demo
        "sourced-public" -> R.string.discovery_sourced
        "visitor-created", "member-created" -> R.string.discovery_member
        else -> R.string.discovery_origin_unknown
    }))
    // The server's sentence says the same, in English only.
    if (card.origin == "sourced-public" || card.nonEndorsement.isNotEmpty())
        Text(stringResource(R.string.discovery_non_participation))
}

@Composable
private fun PublicCardDetail(card: PublicCard, resource: (String) -> Unit, enabled: Boolean) {
    Text(card.title, style = MaterialTheme.typography.headlineSmall)
    Provenance(card)
    if (card.postType.isNotEmpty()) Text(stringResource(postTypeLabel(card.postType)))
    if (card.status.isNotEmpty()) Text(stringResource(statusLabels[card.status] ?: R.string.status_unknown))
    if (card.category.isNotEmpty()) Text(stringResource(categoryLabels[card.category] ?: R.string.category_unknown))
    if (card.summary.isNotEmpty()) Text(card.summary)
    if (card.area.isNotEmpty()) Text(stringResource(R.string.discovery_service_area, card.area))
    if (card.hours.isNotEmpty()) Text(stringResource(R.string.discovery_hours, card.hours))
    if (card.eligibility.isNotEmpty()) Text(stringResource(R.string.discovery_eligibility, card.eligibility))
    if (card.phone.isNotEmpty()) Text(stringResource(R.string.discovery_phone, card.phone))
    if (card.contactUrl.isNotEmpty()) Text(stringResource(R.string.discovery_website, card.contactUrl))
    if (card.sourceName.isNotEmpty()) Text(stringResource(R.string.discovery_source, card.sourceName))
    if (card.sourceUrl.isNotEmpty()) Text(stringResource(R.string.discovery_source_url, card.sourceUrl))
    if (card.retrievedAt.isNotEmpty()) Text(stringResource(R.string.discovery_retrieved, displayTime(card.retrievedAt)))
    if (card.verifiedAt.isNotEmpty()) Text(stringResource(R.string.discovery_verified, displayTime(card.verifiedAt)))
    if (card.capabilities.isNotEmpty()) Text(stringResource(R.string.discovery_capabilities,
        card.capabilities.map { stringResource(categoryLabels[it] ?: R.string.category_other) }.joinToString(", ")))
    if (card.languages.isNotEmpty()) Text(stringResource(R.string.discovery_languages,
        card.languages.joinToString(", ") { Locale.forLanguageTag(it).let { language -> language.getDisplayName(language) } }))
    LinkedResources(card, resource, enabled)
}

@Composable
private fun LinkedResources(card: PublicCard, resource: (String) -> Unit, enabled: Boolean) {
    card.resourceUris.forEachIndexed { index, uri ->
        TextButton(onClick = { resource(uri) }, enabled = enabled) { Text(stringResource(R.string.discovery_linked_resource, index + 1)) }
    }
}
