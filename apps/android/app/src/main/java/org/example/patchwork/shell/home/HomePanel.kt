package org.example.patchwork.shell.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.DEFAULT_DISTANCE_KM
import org.example.patchwork.shell.discovery.DiscoveryQuery
import org.example.patchwork.shell.discovery.DiscoveryViewModel
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.discovery.PublicCard
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.discovery.categoryLabels
import org.example.patchwork.shell.discovery.miles
import org.example.patchwork.shell.discovery.publicRepository
import org.example.patchwork.shell.giving.SupportEntry
import org.example.patchwork.shell.giving.givingEnabled
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.ui.displayDate
import org.example.patchwork.shell.ui.displayTime

/** Where the home screen leads. */
sealed interface HomeLink {
    /** The directory's results for [query], as a list or on the map, with [card] already open. */
    data class Directory(val query: DiscoveryQuery, val card: PublicCard? = null, val map: Boolean = false) : HomeLink
    data object Ask : HomeLink
    data object Volunteer : HomeLink
    data object Organizations : HomeLink
}

@Composable
fun NativeHome(go: (HomeLink) -> Unit) {
    val context = LocalContext.current.applicationContext
    val model: HomeViewModel = viewModel {
        val geography = lazy { bundledGeography(context.assets) }
        val repository = lazy { publicRepository(context, geography.value) }
        HomeViewModel({ repository.value }, { geography.value.postalArea(it) != null },
            givingEnabled = { givingEnabled(PublicApi(BuildConfig.API_BASE_URL)) })
    }
    // Read again each time the screen is opened, as the web page does.
    LaunchedEffect(model) { model.refresh() }
    val owner = checkNotNull(LocalViewModelStoreOwner.current)
    HomePanel(model.state, model::find, model::refresh, { link ->
        // The directory's own view model, which its screen then picks up.
        if (link is HomeLink.Directory) ViewModelProvider(owner)[DiscoveryViewModel::class.java].show(link.query, link.card, link.map)
        go(link)
    }, givingOff = model.givingOff)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomePanel(state: HomeState, find: (String) -> Unit, retry: () -> Unit, open: (HomeLink) -> Unit,
    act: (ListingAction) -> Boolean = phoneApps(), givingOff: Boolean = false) {
    CrisisLines(act)
    HorizontalDivider()
    Heading(stringResource(R.string.home_heading), MaterialTheme.typography.headlineSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { open(HomeLink.Ask) }, modifier = Modifier.testTag("home.ask")) {
            Text(stringResource(R.string.home_ask))
        }
        OutlinedButton(onClick = { open(HomeLink.Directory(nearbyRequests(state.zip))) },
            modifier = Modifier.testTag("home.nearby")) { Text(stringResource(R.string.home_see_nearby)) }
    }
    Nearby(state, find, retry, open)

    Heading(stringResource(R.string.home_start))
    Way("home.needs", R.string.home_needs_title, R.string.home_needs, R.string.home_needs_action) {
        open(HomeLink.Directory(nearbyRequests(state.zip)))
    }
    Way("home.offer", R.string.home_offer_title, R.string.home_offer, R.string.home_offer_action) { open(HomeLink.Volunteer) }
    Way("home.service", R.string.home_service_title, R.string.home_service, R.string.home_service_action) {
        open(HomeLink.Organizations)
    }

    Heading(stringResource(R.string.home_not_emergency))
    Text(stringResource(R.string.home_safety))
    var unopened by remember { mutableStateOf<String?>(null) }
    listOf(Triple("terms", R.string.home_terms, "terms"), Triple("privacy", R.string.home_privacy, "privacy"),
        Triple("guidelines", R.string.home_guidelines, "community-guidelines")).forEach { (tag, label, page) ->
        val link = legalUrl(BuildConfig.API_BASE_URL, page)
        TextButton(onClick = { unopened = link.takeUnless { act(ListingAction.Open(link)) } },
            modifier = Modifier.testTag("home.$tag")) { Text(stringResource(label)) }
    }
    TextButton(onClick = { unopened = SUPPORT_LINK.removePrefix("mailto:").takeUnless { act(ListingAction.Open(SUPPORT_LINK)) } },
        modifier = Modifier.testTag("home.support")) { Text(stringResource(R.string.home_support)) }
    unopened?.let { Text(stringResource(R.string.listing_unopened, it), Modifier.testTag("home.unopened")) }
    SupportEntry(givingOff, act)
}

@Composable
private fun Nearby(state: HomeState, find: (String) -> Unit, retry: () -> Unit, open: (HomeLink) -> Unit) {
    val area = if (state.zip.isEmpty()) stringResource(R.string.home_chicago)
        else stringResource(R.string.home_zip_area, state.zip)
    Heading(stringResource(R.string.home_near, area))
    if (state.zip.isEmpty()) Text(stringResource(R.string.home_preview))
    var zip by rememberSaveable(state.zip) { mutableStateOf(state.zip) }
    OutlinedTextField(zip, { zip = it.take(5) }, singleLine = true, isError = state.unknownZip,
        label = { Text(stringResource(R.string.home_zip)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { find(zip) }),
        modifier = Modifier.fillMaxWidth().testTag("home.zip"))
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (state.unknownZip) Text(stringResource(R.string.home_zip_error), announced.testTag("home.zip.error"),
        color = MaterialTheme.colorScheme.error)
    OutlinedButton(onClick = { find(zip) }, modifier = Modifier.testTag("home.find")) {
        Text(stringResource(R.string.home_find))
    }

    val listings = state.listings
    if (state.failure != null) {
        Text(stringResource(if (state.failure == "MAINTENANCE") R.string.discovery_maintenance else R.string.home_failed),
            announced.testTag("home.error"))
        OutlinedButton(onClick = retry, modifier = Modifier.testTag("home.retry")) { Text(stringResource(R.string.listing_retry)) }
    } else if (listings == null) {
        Text(stringResource(R.string.home_loading), announced.testTag("home.loading"))
    } else Listings(listings, state.zip, open)
    OutlinedButton(onClick = { open(HomeLink.Directory(nearbyPlaces(state.zip))) },
        modifier = Modifier.fillMaxWidth().testTag("home.directory")) { Text(stringResource(R.string.home_directory)) }
    OutlinedButton(onClick = { open(HomeLink.Directory(nearbyPlaces(state.zip), map = true)) },
        modifier = Modifier.fillMaxWidth().testTag("home.map")) { Text(stringResource(R.string.home_map)) }
}

@Composable
private fun Listings(listings: NearbyListings, zip: String, open: (HomeLink) -> Unit) {
    if (listings.stale) Text(stringResource(if (listings.code == "MAINTENANCE") R.string.discovery_maintenance_cached
        else R.string.discovery_cached), Modifier.testTag("home.stale"))
    Text(stringResource(R.string.home_checked, displayTime(listings.fetchedAt.toString())), Modifier.testTag("home.checked"))
    if (listings.places.isEmpty() && listings.requests?.isEmpty() == true) {
        Text(stringResource(R.string.home_empty), Modifier.testTag("home.empty"))
        return
    }
    if (listings.requests == null) {
        Text(stringResource(R.string.home_requests_failed), Modifier.testTag("home.requests.error"))
    } else if (listings.requests.isNotEmpty()) {
        Heading(stringResource(R.string.home_requests), MaterialTheme.typography.titleMedium)
        listings.requests.forEach { card ->
            val category = stringResource(categoryLabels[card.category] ?: R.string.category_unknown)
            val updated = if (card.updatedAt.isEmpty()) null else displayDate(card.updatedAt)
            Excerpt("home.request", card, listOfNotNull(category, updated).joinToString(" · ")) {
                open(HomeLink.Directory(nearbyRequests(zip), card))
            }
        }
    }
    if (listings.places.isEmpty()) return
    Heading(stringResource(R.string.home_places), MaterialTheme.typography.titleMedium)
    listings.places.forEach { card ->
        val date = card.retrievedAt.ifEmpty { card.verifiedAt }
        val checked = if (date.isEmpty()) null
            else stringResource(R.string.home_source_checked, displayDate(date, utcDay = true))
        val distance = card.distanceKm?.let { stringResource(R.string.home_distance, miles(it)) }
        Excerpt("home.place", card, listOfNotNull(card.area.ifEmpty { null }, checked, distance).joinToString(" · ")) {
            open(HomeLink.Directory(nearbyPlaces(zip), card))
        }
    }
    Text(pluralStringResource(R.plurals.home_place_count, listings.placeTotal, listings.placeTotal,
        miles(DEFAULT_DISTANCE_KM.toDouble())), Modifier.testTag("home.count"))
}

@Composable
private fun Excerpt(tag: String, card: PublicCard, about: String, open: () -> Unit) {
    // A member's listing has no label; an origin this app does not know must not pass for one.
    val origin = when (card.origin) {
        "synthetic" -> R.string.home_example
        "sourced-public" -> R.string.home_public_source
        "visitor-created", "member-created" -> null
        else -> R.string.discovery_origin_unknown
    }
    OutlinedCard(onClick = open, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(card.title, style = MaterialTheme.typography.titleMedium)
            if (about.isNotEmpty()) Text(about)
            origin?.let { Text(stringResource(it), style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable
private fun Way(tag: String, title: Int, description: Int, action: Int, open: () -> Unit) {
    OutlinedCard(onClick = open, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(description))
            Text(stringResource(action), color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun Heading(text: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleLarge) {
    Text(text, Modifier.semantics { heading() }, style = style)
}
