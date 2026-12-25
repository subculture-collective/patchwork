package org.example.patchwork.shell.listing

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.admintools.ProviderLinks
import org.example.patchwork.shell.corrections.ListingReport
import org.example.patchwork.shell.ownlistings.OwnListingEntry
import org.example.patchwork.shell.posting.PostingDraft
import org.example.patchwork.shell.posting.request
import org.example.patchwork.shell.saved.SaveListing
import org.example.patchwork.shell.stewardship.ListingClaim
import org.example.patchwork.shell.ui.displayDate

@Composable
fun ListingScreen(target: ListingTarget, ask: (PostingDraft) -> Unit, model: ListingViewModel = viewModel()) {
    val context = LocalContext.current
    val phone = remember(context) { PhoneApps(context) }
    DisposableEffect(target) {
        model.open(target)
        onDispose { model.close() }
    }
    model.state?.takeIf { it.target == target }?.let {
        ListingPanel(it, BuildConfig.WEB_ORIGIN, { model.open(target) }, phone::perform, ask, { uri -> ListingReport(uri) },
            claim = { listing ->
                ListingClaim(listing.uri, listing.source?.claimStatus.orEmpty()) { model.open(target) }
                ProviderLinks(listing.uri, listing.source?.claimStatus.orEmpty())
            },
            save = { SaveListing(target.uri) }, own = { OwnListingEntry(it.uri) })
    }
}

private val categoryLabels = mapOf(
    "food-bank" to R.string.category_food_bank, "clinic" to R.string.category_clinic, "shelter" to R.string.category_shelter,
    "legal-aid" to R.string.category_legal_aid, "hotline" to R.string.category_hotline, "library" to R.string.category_library)

/**
 * [act] returns false when the phone cannot do it, and the listing then shows the text to copy.
 * [ask] opens the composer with a request about this listing. It publishes nothing.
 */
@Composable
fun ListingPanel(state: ListingState, webOrigin: String, retry: () -> Unit, act: (ListingAction) -> Boolean,
    ask: (PostingDraft) -> Unit, report: @Composable (uri: String) -> Unit = {},
    claim: @Composable (Listing) -> Unit = {}, save: @Composable () -> Unit = {}, own: @Composable (Listing) -> Unit = {},
    clock: () -> Instant = Instant::now) {
    val loaded = state.listing
    if (loaded != null) {
        ListingContent(loaded, webOrigin, saved = false, state.target.searchedZip, act, ask, claim, save, clock, own)
        // A demonstration listing takes no corrections, as on the web.
        if (loaded.origin != "synthetic") report(loaded.uri)
        return
    }
    val summary = state.target.summary
    val failure = state.failure
    // A listing the server says is gone shows nothing that was saved about it.
    if (failure != null && failure != "NOT_FOUND") {
        Text(stringResource(if (failure == "MAINTENANCE") R.string.discovery_maintenance else R.string.listing_failed),
            Modifier.testTag("listing.error"))
        if (summary != null) Text(stringResource(R.string.listing_saved), Modifier.testTag("listing.saved"))
        OutlinedButton(onClick = retry, modifier = Modifier.testTag("listing.retry")) { Text(stringResource(R.string.listing_retry)) }
        summary?.let { ListingContent(it.savedListing(), webOrigin, saved = true, state.target.searchedZip, act, ask, claim, save, clock, own) }
        return
    }
    summary?.let { Heading(it.title) }
    if (failure == null) Text(stringResource(R.string.listing_loading), Modifier.testTag("listing.loading"))
    else Text(stringResource(R.string.listing_missing), Modifier.testTag("listing.error"))
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
}

@Composable
private fun Section(title: String, text: String) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text(text)
}

/** The same order as the web listing page. [saved] is the list's summary, which has no address. */
@Composable
private fun ListingContent(listing: Listing, webOrigin: String, saved: Boolean, searchedZip: String,
    act: (ListingAction) -> Boolean, ask: (PostingDraft) -> Unit, claimPart: @Composable (Listing) -> Unit,
    save: @Composable () -> Unit, clock: () -> Instant, own: @Composable (Listing) -> Unit) {
    var unopened by remember(listing) { mutableStateOf<String?>(null) }
    var printFailed by remember(listing) { mutableStateOf(false) }
    fun open(link: String, text: String) { unopened = text.takeUnless { act(ListingAction.Open(link)) } }

    val category = when (listing.category) {
        "", "other" -> ""
        else -> stringResource(categoryLabels[listing.category] ?: R.string.category_unknown)
    }
    val about = listOf(category, listing.area).filter { it.isNotEmpty() }.joinToString(" · ")
    Heading(listing.name)
    if (about.isNotEmpty()) Text(about)
    if (listing.origin == "synthetic") {
        Text(stringResource(R.string.listing_demo), Modifier.testTag("listing.demo"))
        return
    }

    val address = listing.address
    val lastChecked = address?.lastChecked?.let { stringResource(R.string.listing_last_checked, displayDate(it, utcDay = true)) }
    val unknownAvailability =
        if (listing.operationalStatus == "unknown") stringResource(R.string.listing_availability_unknown) else null
    val hoursTitle = stringResource(R.string.listing_hours)
    val visitTitle = stringResource(R.string.listing_before_visit)
    val source = listing.source
    val confirmed = source?.providerConfirmedAt?.takeIf { it.isNotEmpty() }
        ?.let { stringResource(R.string.listing_confirmed, displayDate(it)) }
    val hint = stringResource(R.string.listing_contact_hint)
    val website = listing.website
    val telephone = listing.telephone
    val directions = listing.directions
    val noContact = if (website == null && telephone == null) stringResource(R.string.listing_no_contact) else null
    val approximate = if (directions == null && !saved) stringResource(R.string.listing_approximate) else null
    val claim = when (source?.claimStatus) {
        "claimed" -> stringResource(R.string.listing_claimed)
        "unclaimed" -> stringResource(R.string.listing_unclaimed)
        else -> null
    }
    val disclaimer = source?.let { stringResource(R.string.listing_disclaimer) }
    val sourceLine = source?.let { stringResource(R.string.listing_source, it.name, displayDate(it.retrievedAt, utcDay = true)) }
    val provenance = if (source != null) null else stringResource(when (listing.origin) {
        "sourced-public" -> R.string.discovery_sourced
        "visitor-created", "member-created" -> R.string.discovery_member
        else -> R.string.discovery_origin_unknown
    })
    val url = shareUrl(webOrigin, listing.uri)
    val now = clock()
    val profile = listing.services?.takeIf { it.services.isNotEmpty() || it.unreadable }
    val sections = profile?.let { serviceSections(it, now) }.orEmpty()
    val servicesTitle = stringResource(R.string.services_heading)
    val servicesNote = listOfNotNull(
        profile?.organizationName?.takeIf { it.isNotEmpty() },
        if (profile?.fromWebsite == true) stringResource(R.string.services_from_website) else null,
        if (profile?.unreadable == true) stringResource(R.string.services_incomplete) else null)
    val incomplete = stringResource(R.string.services_incomplete)

    if (address != null) {
        Text(address.street, Modifier.testTag("listing.address"), fontWeight = FontWeight.Bold)
        lastChecked?.let { Text(it, Modifier.testTag("listing.lastChecked")) }
    }
    unknownAvailability?.let { Text(it) }
    if (listing.hours.isNotEmpty()) Section(hoursTitle, listing.hours)
    if (listing.visitNotes.isNotEmpty()) Section(visitTitle, listing.visitNotes)
    profile?.let { ServiceDetails(listing.uri, it, sections, now, ::open) }
    confirmed?.let { Text(it, Modifier.testTag("listing.confirmed"), fontWeight = FontWeight.Bold) }
    Text(hint)

    if (website != null) Button(onClick = { open(website, website) },
        modifier = Modifier.fillMaxWidth().testTag("listing.website")) { Text(stringResource(R.string.listing_website)) }
    if (telephone != null) Button(onClick = { open(telephone, listing.phone) },
        modifier = Modifier.fillMaxWidth().testTag("listing.call")) { Text(stringResource(R.string.listing_call, listing.phone)) }
    if (address != null && directions != null) Button(onClick = { open(directions, address.street) },
        modifier = Modifier.fillMaxWidth().testTag("listing.directions")) { Text(stringResource(R.string.listing_directions)) }
    OutlinedButton(onClick = { unopened = url.takeUnless { act(ListingAction.Share(listing.name, url)) } },
        modifier = Modifier.fillMaxWidth().testTag("listing.share")) { Text(stringResource(R.string.listing_share)) }
    // Only a listing read just now is printed; paper cannot say later that it was out of date.
    if (!saved) {
        val page = ListingPage(listing.name, listOfNotNull(
            about.takeIf { it.isNotEmpty() }?.let { ListingParagraph(it) },
            address?.let { ListingParagraph(listOfNotNull(it.street, lastChecked).joinToString("\n")) },
            unknownAvailability?.let { ListingParagraph(it) },
            listing.hours.takeIf { it.isNotEmpty() }?.let { ListingParagraph(it, hoursTitle) },
            listing.visitNotes.takeIf { it.isNotEmpty() }?.let { ListingParagraph(it, visitTitle) },
            servicesNote.takeIf { it.isNotEmpty() }?.let { ListingParagraph(it.joinToString("\n"), servicesTitle) },
            *sections.map { section ->
                ListingParagraph((section.parts.map { part ->
                    listOfNotNull(part.text, part.apply, part.confirmed, part.source.sourceName.takeIf { it.isNotEmpty() })
                        .joinToString("\n")
                } + listOfNotNull(incomplete.takeIf { section.service.incomplete })).joinToString("\n\n"),
                    section.service.name)
            }.toTypedArray(),
            confirmed?.let { ListingParagraph(it) },
            ListingParagraph(hint),
            telephone?.let { ListingParagraph(listing.phone) },
            website?.let { ListingParagraph(it) },
            noContact?.let { ListingParagraph(it) },
            approximate?.let { ListingParagraph(it) },
            sourceLine?.let { ListingParagraph(it) },
            disclaimer?.let { ListingParagraph(it) },
            provenance?.let { ListingParagraph(it) },
            ListingParagraph(url)))
        OutlinedButton(onClick = { printFailed = !act(ListingAction.Print(page)) },
            modifier = Modifier.fillMaxWidth().testTag("listing.print")) { Text(stringResource(R.string.listing_print)) }
    }
    save()
    own(listing)
    val request = listing.request(stringResource(R.string.posting_listing_title, listing.name), searchedZip)
    OutlinedButton(onClick = { ask(request) },
        modifier = Modifier.fillMaxWidth().testTag("listing.ask")) { Text(stringResource(R.string.posting_ask_community)) }
    if (address != null && directions != null) org.example.patchwork.shell.travel.TravelSection(
        listing.uri, address.latitude, address.longitude) { open(directions, address.street) }
    unopened?.let { Text(stringResource(R.string.listing_unopened, it), Modifier.testTag("listing.unopened")) }
    if (printFailed) Text(stringResource(R.string.listing_print_failed), Modifier.testTag("listing.printFailed"))
    noContact?.let { Text(it, Modifier.testTag("listing.noContact")) }
    approximate?.let { Text(it, Modifier.testTag("listing.approximate")) }

    if (source != null) {
        claim?.let { Text(it) }
        webLink(source.url)?.let { link ->
            TextButton(onClick = { open(link, link) }, modifier = Modifier.testTag("listing.sourceLink")) {
                Text(stringResource(R.string.listing_public_source))
            }
        }
        disclaimer?.let { Text(it) }
        sourceLine?.let { Text(it, Modifier.testTag("listing.source")) }
        // Only a listing read just now says whether it can be claimed.
        if (!saved) claimPart(listing)
    }
    provenance?.let { Text(it) }
}
