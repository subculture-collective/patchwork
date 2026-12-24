package org.example.patchwork.shell.discovery

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import org.example.patchwork.shell.R

internal val kindLabels = mapOf(DiscoveryKind.REQUESTS to R.string.discovery_requests, DiscoveryKind.OFFERS to R.string.discovery_offers,
    DiscoveryKind.POSTS to R.string.discovery_posts, DiscoveryKind.RESOURCES to R.string.discovery_resources,
    DiscoveryKind.VOLUNTEERS to R.string.discovery_volunteers, DiscoveryKind.ORGANIZATIONS to R.string.discovery_organizations)
internal val categoryLabels = mapOf(
    "" to R.string.discovery_all_categories, "food" to R.string.category_food,
    "shelter" to R.string.category_shelter, "medical" to R.string.category_medical,
    "transport" to R.string.category_transport, "childcare" to R.string.category_childcare, "other" to R.string.category_other,
    "food-bank" to R.string.category_food_bank, "clinic" to R.string.category_clinic,
    "legal-aid" to R.string.category_legal_aid, "hotline" to R.string.category_hotline, "library" to R.string.category_library)
internal val statusLabels = mapOf(
    "open" to R.string.status_open, "in-progress" to R.string.status_in_progress, "resolved" to R.string.status_resolved,
    "closed" to R.string.status_closed, "unverified" to R.string.status_unverified,
    "community-verified" to R.string.status_community_verified, "partner-verified" to R.string.status_partner_verified,
    "immediate" to R.string.status_immediate, "within-24h" to R.string.status_within_day,
    "scheduled" to R.string.status_scheduled, "unavailable" to R.string.status_unavailable)
internal val serviceLabels = mapOf(
    "" to R.string.discovery_all_services, "food" to R.string.service_food, "housing" to R.string.service_housing,
    "health" to R.string.service_health, "legal" to R.string.service_legal, "clothing" to R.string.service_clothing,
    "hygiene" to R.string.service_hygiene, "benefits" to R.string.service_benefits, "transport" to R.string.service_transport,
    "disability" to R.string.service_disability, "employment" to R.string.service_employment,
    "youth" to R.string.service_youth, "reentry" to R.string.service_reentry, "community" to R.string.service_community)
internal val programLabels = mapOf(
    "" to R.string.discovery_all_programs, "wic" to R.string.program_wic, "snap" to R.string.program_snap,
    "tanf" to R.string.program_tanf, "medicaid" to R.string.program_medicaid,
    "social-security" to R.string.program_social_security, "va-benefits" to R.string.program_va_benefits,
    "vet-center" to R.string.program_vet_center, "public-housing" to R.string.program_public_housing,
    "housing-vouchers" to R.string.program_housing_vouchers, "housing-counseling" to R.string.program_housing_counseling)
internal val ageLabels = mapOf(0 to R.string.discovery_any_age, 24 to R.string.discovery_age_day,
    168 to R.string.discovery_age_week, 720 to R.string.discovery_age_month)

private val problemLabels = mapOf(LocationProblem.DENIED to R.string.discovery_location_denied,
    LocationProblem.BLOCKED to R.string.discovery_location_blocked, LocationProblem.OFF to R.string.discovery_location_off,
    LocationProblem.UNAVAILABLE to R.string.discovery_location_unavailable,
    LocationProblem.TIMEOUT to R.string.discovery_location_timeout, LocationProblem.AIRPLANE to R.string.discovery_location_airplane)

@Composable
internal fun datasetLabel(dataset: String) = stringResource(when (dataset) {
    "community" -> R.string.discovery_community; "demo" -> R.string.discovery_demo_only; else -> R.string.discovery_all_data
})

/** Kilometres in, miles out: the web app shows miles in every language. */
internal fun miles(kilometers: Double, locale: Locale): String {
    val value = kilometers / 1.609344
    return NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = if (value >= 10) 0 else 1 }.format(value)
}

@Composable
internal fun miles(kilometers: Double) = miles(kilometers, LocalConfiguration.current.locales[0])

@Composable
internal fun distanceChoiceLabel(kilometers: Int) = stringResource(R.string.discovery_distance_within, miles(kilometers.toDouble()))

/** How far a result is, and from what. */
@Composable
internal fun ResultDistance(kilometers: Double, state: DiscoveryState) {
    val distance = miles(kilometers)
    Text(when {
        state.position != null -> stringResource(R.string.discovery_distance_you, distance)
        state.query.postalCode.isNotEmpty() -> stringResource(R.string.discovery_distance_zip, distance, state.query.postalCode)
        state.query.savedCenter != null -> stringResource(
            if (state.query.savedCenter.fromMap) R.string.places_distance else R.string.saved_distance_area, distance)
        else -> stringResource(R.string.discovery_distance_county, distance)
    }, Modifier.testTag("discovery.distance"))
}

@Composable
private fun filterLabel(filter: DiscoveryFilter, query: DiscoveryQuery): String = when (filter) {
    DiscoveryFilter.TYPE -> stringResource(kindLabels.getValue(query.kind))
    DiscoveryFilter.CATEGORY -> stringResource(categoryLabels[query.category] ?: R.string.category_unknown)
    DiscoveryFilter.SERVICE -> stringResource(serviceLabels[query.service] ?: R.string.category_unknown)
    DiscoveryFilter.PROGRAM -> stringResource(programLabels[query.program] ?: R.string.category_unknown)
    DiscoveryFilter.LIBRARIES -> stringResource(R.string.discovery_include_libraries)
    DiscoveryFilter.DISTANCE -> distanceChoiceLabel(query.radiusKm)
    DiscoveryFilter.URGENCY -> stringResource(R.string.discovery_urgency_at_least, query.urgency)
    DiscoveryFilter.AGE -> stringResource(ageLabels[query.maxAgeHours] ?: R.string.discovery_any_age)
    DiscoveryFilter.STATUS -> stringResource(statusLabels[query.status] ?: R.string.status_unknown)
    DiscoveryFilter.DATASET -> datasetLabel(query.dataset)
}

/** The filters behind the current results, each removable, and all of them at once. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ActiveFilters(query: DiscoveryQuery, enabled: Boolean, load: (DiscoveryQuery) -> Unit) {
    val filters = query.activeFilters()
    if (filters.isEmpty()) return
    FlowRow(Modifier.fillMaxWidth().testTag("discovery.filters"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        filters.forEach { filter ->
            val label = filterLabel(filter, query)
            val remove = stringResource(R.string.discovery_remove_filter, label)
            InputChip(selected = true, onClick = { load(query.without(filter)) }, enabled = enabled,
                label = { Text(label) }, trailingIcon = { Icon(Icons.Default.Close, contentDescription = null) },
                modifier = Modifier.testTag("discovery.chip.$filter").semantics { contentDescription = remove })
        }
        TextButton(onClick = { load(query.cleared()) }, enabled = enabled, modifier = Modifier.testTag("discovery.clear")) {
            Text(stringResource(R.string.discovery_clear_all))
        }
    }
}

/** The button for the phone's position, and what came of it. */
@Composable
internal fun PositionControls(state: DiscoveryState, near: () -> Unit, clearArea: () -> Unit) {
    val located = state.position != null || state.query.postalCode.isNotEmpty() || state.query.countyId.isNotEmpty() ||
        state.query.savedCenter != null
    OutlinedButton(onClick = near, enabled = !state.busy && !state.locating, modifier = Modifier.testTag("discovery.near")) {
        Text(stringResource(if (state.position == null) R.string.discovery_use_location else R.string.discovery_update_location))
    }
    val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (state.locating) Text(stringResource(R.string.discovery_locating), status.testTag("discovery.locating"))
    state.problem?.let { Text(stringResource(problemLabels.getValue(it)), status.testTag("discovery.location.problem")) }
    if (state.position != null) Text(stringResource(R.string.discovery_near_you), status.testTag("discovery.location.active"))
    state.query.savedCenter?.let { Text(stringResource(if (it.fromMap) R.string.places_area_active else R.string.saved_area_active), status.testTag("discovery.area.saved")) }
    if (located) {
        // The server orders resources by distance; it ranks requests by distance and age together.
        if (state.query.kind == DiscoveryKind.RESOURCES) Text(stringResource(R.string.discovery_nearest_first))
        TextButton(onClick = clearArea, enabled = !state.busy, modifier = Modifier.testTag("discovery.area.clear")) {
            Text(stringResource(R.string.discovery_clear_area))
        }
    }
}
