package org.example.patchwork.shell.listingreview

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.categoryLabels
import org.example.patchwork.shell.discovery.serviceLabels
import org.example.patchwork.shell.listing.webLink
import org.example.patchwork.shell.moderation.Fact
import org.example.patchwork.shell.moderation.Question
import org.example.patchwork.shell.moderation.Subheading
import org.example.patchwork.shell.ui.displayDate
import org.json.JSONArray

/** One row of the list, and the top of the open change. */
@Composable
internal fun SourceSummary(item: SourceItem) {
    Text(item.name, style = MaterialTheme.typography.titleMedium)
    Fact(R.string.source_kind, item.kind.label?.let { stringResource(it) } ?: unknown(item.kindSent))
    Text(stringResource(R.string.source_read, item.sourceName, displayDate(item.readAt)))
    val fields = item.fields.map { fieldName(it) }
    Fact(R.string.source_fields, fields.ifEmpty { listOf(stringResource(R.string.source_none)) }.joinToString())
    if (item.status != SourceStatus.PENDING) Fact(R.string.review_status, stringResource(item.status.label))
}

/** Everything there is to compare before a decision. */
@Composable
internal fun SourceBody(item: SourceItem, enabled: Boolean, inspect: (ServiceItem) -> Unit) {
    SourceSummary(item)
    item.decisionReason?.let { Fact(R.string.source_reason, it) }
    // A new listing has no page yet.
    if (item.kind != SourceKind.NEW) ListingLink(item.listing, "review.listing.${item.id}")

    Subheading(R.string.source_reasons)
    if (item.reasons.isEmpty()) Text(stringResource(R.string.source_none))
    item.reasons.forEachIndexed { index, reason ->
        Text(reasonLabels[reason]?.let { stringResource(it) } ?: unknown(reason), Modifier.testTag("review.why.$index"))
    }

    Subheading(R.string.source_comparison)
    Text(stringResource(when {
        item.kind == SourceKind.MISSING -> R.string.source_missing_help
        item.kind == SourceKind.NEW -> R.string.source_new_help
        item.fields.isEmpty() -> R.string.source_same_help
        else -> R.string.source_now_help
    }))
    item.fields.forEach { field ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("review.compare.$field")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(fieldName(field), style = MaterialTheme.typography.titleSmall)
                if (item.kind != SourceKind.NEW) Fact(R.string.source_now, value(field, item.now?.get(field)))
                Fact(R.string.source_proposed, value(field, item.proposed?.get(field)))
            }
        }
    }
    SourceRest(item)
    SourceEvidence(item)

    Subheading(R.string.source_services)
    if (item.services.isEmpty()) Text(stringResource(R.string.source_no_services))
    item.services.forEachIndexed { index, service ->
        OutlinedButton(onClick = { inspect(service) }, enabled = enabled, modifier = Modifier.testTag("review.service.$index")) {
            Text(stringResource(R.string.source_service, service.name))
        }
    }
}

/** What the source and the listing agree on, for whoever has to recognize the place. */
@Composable
private fun SourceRest(item: SourceItem) {
    val rest = item.proposed.orEmpty().keys - item.fields.toSet()
    if (rest.isEmpty()) return
    var shown by remember { mutableStateOf(false) }
    val visibility = stringResource(if (shown) R.string.services_check_shown else R.string.services_check_hidden)
    OutlinedButton(onClick = { shown = !shown },
        modifier = Modifier.testTag("review.rest").semantics { stateDescription = visibility }) { Text(stringResource(R.string.source_rest)) }
    if (shown) rest.sortedBy { field -> fieldLabels.keys.indexOf(field).let { if (it < 0) fieldLabels.size else it } }.forEach {
        Text(stringResource(R.string.moderation_fact, fieldName(it), value(it, item.proposed?.get(it))))
    }
}

@Composable
private fun SourceEvidence(item: SourceItem) {
    Subheading(R.string.source_evidence)
    val page = item.sourceUrl?.let(::webLink)
    if (page == null) Text(stringResource(R.string.source_no_evidence)) else {
        val links = LocalUriHandler.current
        var leaving by remember { mutableStateOf(false) }
        Text(page)
        TextButton(onClick = { leaving = true }, modifier = Modifier.testTag("review.evidence")) { Text(stringResource(R.string.source_open_page)) }
        if (leaving) Question(R.string.source_leave, "review.leave", R.string.source_open_page, false, { leaving = false }, {
            leaving = false
            runCatching { links.openUri(page) }
        }) { Text(stringResource(R.string.source_leave_help, page)) }
    }
    Fact(R.string.source_sha, item.sha256)
}

/** Why a waiting change can be dismissed but not applied. */
@Composable
internal fun SourceApplyNote(item: SourceItem) {
    if (item.status != SourceStatus.PENDING || item.contact.isNotEmpty() || item.kind == SourceKind.UNKNOWN) return
    Text(stringResource(if (item.kind == SourceKind.CONTACT) R.string.source_apply_hidden else R.string.source_apply_none),
        Modifier.testTag("review.applyNote"))
}

/** Exactly what applying puts on the listing. */
@Composable
internal fun SourceEffect(item: SourceItem) = item.contact.forEach {
    Text(stringResource(R.string.moderation_change, fieldName(it), value(it, item.now?.get(it)), value(it, item.proposed?.get(it))),
        Modifier.testTag("review.effect.$it"))
}

// ---- Words

@Composable
private fun unknown(sent: String) = stringResource(R.string.source_unknown, sent)

@Composable
private fun fieldName(field: String) = fieldLabels[field]?.let { stringResource(it) } ?: unknown(field)

@Composable
private fun value(field: String, value: Any?): String {
    val labels = valueLabels[field]
    return when {
        value == null -> stringResource(R.string.source_nothing)
        labels != null -> (if (value is JSONArray) List(value.length()) { value.get(it).toString() } else listOf(value.toString()))
            .map { word -> labels[word]?.let { stringResource(it) } ?: unknown(word) }.joinToString()
        value is String || value is Number -> value.toString()
        else -> unknown(value.toString())
    }
}

/** In the order in which they are shown. */
private val fieldLabels = mapOf(
    "name" to R.string.review_field_name, "category" to R.string.source_field_category, "services" to R.string.source_field_services,
    PHONE_FIELD to R.string.corrections_field_phone, WEBSITE_FIELD to R.string.corrections_field_url,
    "usualHours" to R.string.source_field_hours, "publicAccess" to R.string.source_field_access,
    "streetAddress" to R.string.source_field_street, "city" to R.string.source_field_city, "state" to R.string.source_field_state,
    "postalCode" to R.string.source_field_zip, "countyId" to R.string.source_field_county,
    "latitude" to R.string.source_field_latitude, "longitude" to R.string.source_field_longitude,
    "coordinateBasis" to R.string.source_field_basis, "claimStatus" to R.string.source_field_claim,
    "id" to R.string.source_field_id, "sourceId" to R.string.source_field_source)

/** Fields whose values are words from a fixed list. */
private val valueLabels = mapOf(
    "category" to categoryLabels, "services" to serviceLabels,
    "coordinateBasis" to mapOf("publisher-address" to R.string.source_basis_publisher,
        "census-address-range" to R.string.source_basis_census),
    "claimStatus" to mapOf("unclaimed" to R.string.source_unclaimed))

private val reasonLabels = mapOf(
    "source-date-outside-valid-window" to R.string.source_why_date_window, "new-listing" to R.string.source_why_new,
    "record-origin-conflict" to R.string.source_why_origin, "invalid-imported-snapshot" to R.string.source_why_snapshot,
    "source-identity-conflict" to R.string.source_why_identity, "source-url-changed" to R.string.source_why_url,
    "source-date-regressed" to R.string.source_why_older, "changed-source-not-newer" to R.string.source_why_not_newer,
    "provider-or-reviewed-profile" to R.string.source_why_provider, "listing-withdrawn" to R.string.source_why_withdrawn,
    "pending-correction" to R.string.source_why_correction, "contact-diverged-from-import" to R.string.source_why_contact,
    "non-contact-change" to R.string.source_why_other, "contact-removed" to R.string.source_why_removed,
    "website-requires-review" to R.string.source_why_website, "phone-requires-review" to R.string.source_why_phone,
    "absent-from-candidate-feed" to R.string.source_why_absent)

@get:StringRes
private val SourceKind.label get() = when (this) {
    SourceKind.CONTACT -> R.string.source_kind_contact
    SourceKind.REVIEW -> R.string.source_kind_review
    SourceKind.NEW -> R.string.source_kind_new
    SourceKind.MISSING -> R.string.source_kind_missing
    SourceKind.UNKNOWN -> null
}

@get:StringRes
private val SourceStatus.label get() = when (this) {
    SourceStatus.PENDING -> R.string.source_pending
    SourceStatus.APPLIED -> R.string.source_applied
    SourceStatus.DISMISSED -> R.string.source_dismissed
    SourceStatus.SUPERSEDED -> R.string.source_superseded
    SourceStatus.UNKNOWN -> R.string.moderation_unknown
}
