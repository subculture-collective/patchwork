package org.example.patchwork.shell.offers

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PublicCard
import org.example.patchwork.shell.discovery.categoryLabels
import org.example.patchwork.shell.discovery.miles
import org.example.patchwork.shell.discovery.statusLabels
import org.example.patchwork.shell.groups.shortDid
import org.example.patchwork.shell.listing.ListingScreen
import org.example.patchwork.shell.listing.ListingTarget
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.profile.volunteerProfileScreen
import org.example.patchwork.shell.safety.RecordSafety
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayTime

val offersScreen = MemberScreen("offers", R.string.offers_title) { member ->
    val links = LocalMemberLinks.current
    val model: OffersViewModel = viewModel { OffersViewModel(OffersApi(member.api, member.did)) }
    LaunchedEffect(Unit) {
        links.post?.let {
            model.open(it)
            links.postOpened()
        } ?: model.reload()
    }
    BackHandler(enabled = model.state.uri != null) {
        if (model.state.listing != null) model.listing(null) else model.open(null)
    }
    OffersPanel(model.state, model, { links.open(volunteerProfileScreen) }) { ListingScreen(ListingTarget(it, "all"), links.ask) }
}

private val offerStatus = mapOf("pending" to R.string.offers_status_pending, "accepted" to R.string.offers_status_accepted,
    "declined" to R.string.offers_status_declined, "cancelled" to R.string.offers_status_cancelled,
    "expired" to R.string.offers_status_expired)
private val agreementStatus = mapOf("active" to R.string.offers_arrangement_active,
    "completed" to R.string.offers_arrangement_completed, "cancelled" to R.string.offers_arrangement_cancelled,
    "expired" to R.string.offers_arrangement_expired)

/** On a public post: the way to answer it, or why it cannot be answered. */
@Composable
fun RespondEntry(card: PublicCard, respond: (String) -> Unit) {
    val ask = card.postType == "offer"
    val closed = AidPost(card.id, card.title, card.summary, card.postType, card.status, card.origin).closed()
    if (closed == Closed.DEMO || closed == Closed.ENDED) Text(stringResource(closedText(closed, ask)), Modifier.testTag("respond.closed"))
    else Button(onClick = { respond(card.id) }, modifier = Modifier.testTag("respond.open")) {
        Text(stringResource(if (ask) R.string.offers_ask else R.string.offers_offer))
    }
}

@StringRes
private fun closedText(closed: Closed, ask: Boolean): Int = when (closed) {
    Closed.DEMO -> if (ask) R.string.offers_demo_offer else R.string.offers_demo_request
    Closed.ENDED -> if (ask) R.string.offers_ended_offer else R.string.offers_ended_request
    Closed.UNKNOWN -> R.string.offers_unknown_post
}

@Composable
fun OffersPanel(state: OffersState, actions: OffersActions, openProfile: () -> Unit, listing: @Composable (String) -> Unit) {
    if (state.listing != null) {
        Back(R.string.offers_back_suggestions) { actions.listing(null) }
        listing(state.listing)
        return
    }
    val idle = !state.busy
    if (state.uri != null) Back(R.string.offers_back) { actions.open(null) }
    state.notice?.let { Text(stringResource(it), Modifier.testTag("offers.notice").semantics { liveRegion = LiveRegionMode.Polite }) }
    if (state.busy) Text(stringResource(R.string.offers_loading),
        Modifier.testTag("offers.loading").semantics { liveRegion = LiveRegionMode.Polite })
    state.loadFailure?.let {
        Text(stringResource(it), Modifier.testTag("offers.error").semantics { liveRegion = LiveRegionMode.Polite })
    }
    OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("offers.refresh")) {
        Text(stringResource(R.string.offers_refresh))
    }
    if (state.uri == null) {
        state.mine?.let { OffersList(it, state, actions) }
        return
    }
    state.post?.let {
        PostSummary(it)
        if (!state.owner) RecordSafety(it.uri)
    }
    if (state.gone) Text(stringResource(R.string.offers_gone), Modifier.testTag("offers.gone"))
    val mine = state.mine ?: return
    if (state.owner) OwnerView(state.uri, state, mine, idle, actions)
    else ResponderView(state.uri, state, mine, idle, actions, openProfile)
}

@Composable
private fun Back(@StringRes text: Int, back: () -> Unit) {
    TextButton(onClick = back, modifier = Modifier.testTag("offers.back")) { Text(stringResource(text)) }
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun PostSummary(post: AidPost) {
    Text(post.title, Modifier.testTag("offers.post").semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(statusLabels[post.status] ?: R.string.status_unknown))
    if (post.summary.isNotEmpty()) Text(post.summary)
}

@Composable
private fun OffersList(mine: Coordination, state: OffersState, actions: OffersActions) {
    val received = mine.offers.filter { it.received }
    // Every request that is still open is listed, even without offers, because it has places and suggestions.
    val own = (received.filter { it.pending }.map { it.uri } + mine.pickups.filterNot { it.finished }.map { it.uri } +
        received.map { it.uri }).distinct()
    Heading(stringResource(R.string.offers_own_posts))
    if (own.isEmpty()) Text(stringResource(R.string.offers_own_none), Modifier.testTag("offers.own.none"))
    own.forEach { uri ->
        val answers = received.filter { it.uri == uri }
        val pickup = mine.pickup(uri)
        ListRow({ actions.open(uri) }, "offers.own") {
            Text(state.titles[uri] ?: stringResource(if (answers.any { it.ask }) R.string.offers_your_offer else R.string.offers_your_request),
                style = MaterialTheme.typography.titleMedium)
            val pending = answers.count { it.pending }
            Text(if (pending == 0) stringResource(R.string.offers_waiting_none) else pluralStringResource(R.plurals.offers_waiting, pending, pending))
            if (pickup?.configured == true) Text(places(pickup))
        }
    }
    Heading(stringResource(R.string.offers_sent_heading))
    val sent = mine.offers.filterNot { it.received }
    if (sent.isEmpty()) Text(stringResource(R.string.offers_sent_none), Modifier.testTag("offers.sent.none"))
    sent.forEach { offer ->
        ListRow({ actions.open(offer.uri) }, "offers.sent") {
            Text(stringResource(if (offer.ask) R.string.offers_sent_ask else R.string.offers_sent_offer), style = MaterialTheme.typography.titleMedium)
            OfferText(offer, mine)
        }
    }
}

@Composable
private fun ListRow(open: () -> Unit, tag: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(onClick = open, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun OfferText(offer: Offer, mine: Coordination) {
    val agreement = mine.agreement(offer)
    Text(stringResource(if (offer.status == "accepted" && agreement != null) agreementStatus[agreement.status] ?: R.string.status_unknown
        else offerStatus[offer.status] ?: R.string.status_unknown))
    offer.note?.let { Text(it) }
    if (offer.pending) Text(stringResource(R.string.offers_expires, displayTime(offer.expiresAt)))
}

/** What happens after an acceptance. Messages and meeting times are not in the app yet, so it points to the website. */
@Composable
private fun NextStep(agreement: Agreement) {
    Text(stringResource(R.string.offers_connected, shortDid(agreement.counterpart)))
    if (agreement.status == "active") Text(stringResource(R.string.offers_next_step), Modifier.testTag("offers.next"))
}

@Composable
private fun ResponderView(uri: String, state: OffersState, mine: Coordination, idle: Boolean, actions: OffersActions, openProfile: () -> Unit) {
    val answers = mine.offers.filter { it.uri == uri && !it.received }
    val standing = mine.standing(uri)
    if (answers.isNotEmpty()) Heading(stringResource(R.string.offers_your_answer))
    (standing?.let(::listOf) ?: answers.take(1)).forEach { offer ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("offers.answer")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OfferText(offer, mine)
                if (offer.pending) OutlinedButton(onClick = { actions.decide(offer, Decision.WITHDRAW) }, enabled = idle,
                    modifier = Modifier.testTag("offers.withdraw")) {
                    Text(stringResource(if (offer.ask) R.string.offers_withdraw_ask else R.string.offers_withdraw))
                }
                mine.agreement(offer)?.let { NextStep(it) }
            }
        }
    }
    val post = state.post ?: return
    if (standing != null) return
    val ask = post.type == "offer"
    post.closed()?.let {
        Text(stringResource(closedText(it, ask)), Modifier.testTag("offers.closed"))
        return
    }
    Heading(stringResource(if (ask) R.string.offers_how_ask else R.string.offers_how_offer))
    if (post.status == "in-progress") Text(stringResource(R.string.offers_in_progress), Modifier.testTag("offers.inProgress"))
    Text(stringResource(if (ask) R.string.offers_ask_privacy else R.string.offers_privacy))
    OutlinedTextField(state.note, actions::note, enabled = idle, minLines = 3,
        label = { Text(stringResource(if (ask) R.string.offers_ask_note else R.string.offers_note)) },
        modifier = Modifier.fillMaxWidth().testTag("offers.note"))
    Text(stringResource(if (ask) R.string.offers_ask_sequence else R.string.offers_sequence))
    if (state.needsProfile) OutlinedButton(onClick = openProfile, enabled = idle, modifier = Modifier.testTag("offers.profile")) {
        Text(stringResource(R.string.offers_open_profile))
    }
    Button(onClick = actions::respond, enabled = idle, modifier = Modifier.testTag("offers.respond")) {
        Text(stringResource(if (ask) R.string.offers_ask else R.string.offers_offer))
    }
}

@Composable
private fun OwnerView(uri: String, state: OffersState, mine: Coordination, idle: Boolean, actions: OffersActions) {
    val answers = mine.offers.filter { it.uri == uri && it.received }
    val pickup = mine.pickup(uri)
    Heading(stringResource(R.string.offers_received))
    if (pickup?.configured != true) Text(stringResource(if (state.post?.type == "offer") R.string.offers_owner_offer else R.string.offers_owner_request))
    if (pickup?.full == true) Text(stringResource(R.string.offers_full), Modifier.testTag("offers.full"))
    if (answers.isEmpty()) Text(stringResource(R.string.offers_received_none), Modifier.testTag("offers.received.none"))
    if (answers.any { it.pending }) Text(stringResource(R.string.offers_identity))
    // The ones waiting for an answer come first.
    answers.sortedBy { !it.pending }.forEach { offer ->
        key(offer.id) { ReceivedOffer(offer, mine, idle, pickup?.full != true, actions) }
    }
    if (pickup == null || pickup.finished) return
    PickupPlaces(pickup, idle, actions)
    if (pickup.status in setOf("open", "triaged")) Suggestions(state, idle, actions)
}

@Composable
private fun ReceivedOffer(offer: Offer, mine: Coordination, idle: Boolean, room: Boolean, actions: OffersActions) {
    var confirming by remember { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().testTag("offers.received")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OfferText(offer, mine)
            if (offer.pending) {
                Button(onClick = { confirming = true }, enabled = idle && room, modifier = Modifier.testTag("offers.accept")) {
                    Text(stringResource(R.string.offers_accept))
                }
                OutlinedButton(onClick = { actions.decide(offer, Decision.DECLINE) }, enabled = idle, modifier = Modifier.testTag("offers.decline")) {
                    Text(stringResource(R.string.offers_decline))
                }
            }
            mine.agreement(offer)?.let { NextStep(it) }
        }
    }
    if (confirming && offer.pending) Confirm(R.string.offers_accept_question, R.string.offers_accept_explained, R.string.offers_accept,
        "offers.accept", { confirming = false }) { actions.decide(offer, Decision.ACCEPT) }
}

@Composable
private fun Confirm(@StringRes title: Int, @StringRes text: Int, @StringRes yes: Int, tag: String, close: () -> Unit, act: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(title)) }, text = { Text(stringResource(text)) },
        confirmButton = {
            TextButton(onClick = { close(); act() }, modifier = Modifier.testTag("$tag.confirm")) { Text(stringResource(yes)) }
        },
        dismissButton = {
            TextButton(onClick = close, modifier = Modifier.testTag("$tag.cancel")) { Text(stringResource(R.string.offers_go_back)) }
        })
}

@Composable
private fun places(pickup: Pickup) = stringResource(R.string.offers_places, pickup.occupied, pickup.capacity, pickup.active)

@Composable
private fun PickupPlaces(pickup: Pickup, idle: Boolean, actions: OffersActions) {
    Heading(stringResource(R.string.offers_pickup))
    Text(places(pickup), Modifier.testTag("offers.places"))
    if (!pickup.open) {
        Text(stringResource(R.string.offers_pickup_unknown), Modifier.testTag("offers.pickup.unknown"))
        return
    }
    Text(stringResource(R.string.offers_pickup_policy))
    var chosen by remember(pickup) { mutableIntStateOf(pickup.capacity.coerceIn(pickup.places)) }
    val label = stringResource(R.string.offers_capacity, chosen)
    ChoiceMenu(chosen, pickup.places.toList(), { if (it == chosen) label else it.toString() }, idle, "offers.capacity") { chosen = it }
    Button(onClick = { actions.setCapacity(chosen) }, enabled = idle && !(pickup.configured && chosen == pickup.capacity),
        modifier = Modifier.testTag("offers.capacity.save")) { Text(stringResource(R.string.offers_capacity_save)) }
    if (!pickup.configured) return
    var confirming by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { confirming = true }, enabled = idle && pickup.canClose, modifier = Modifier.testTag("offers.pickup.close")) {
        Text(stringResource(R.string.offers_pickup_close))
    }
    if (pickup.active > 0) Text(stringResource(R.string.offers_refused_active), style = MaterialTheme.typography.bodySmall)
    if (confirming) Confirm(R.string.offers_pickup_question, R.string.offers_pickup_explained, R.string.offers_pickup_close,
        "offers.pickup.close", { confirming = false }, actions::closePickup)
}

@Composable
private fun Suggestions(state: OffersState, idle: Boolean, actions: OffersActions) {
    Heading(stringResource(R.string.offers_suggested))
    Text(stringResource(R.string.offers_suggested_help), Modifier.testTag("offers.suggested.help"))
    OutlinedTextField(state.languages, { actions.search(it, state.needs) }, enabled = idle,
        label = { Text(stringResource(R.string.offers_languages)) }, supportingText = { Text(stringResource(R.string.offers_languages_example)) },
        modifier = Modifier.fillMaxWidth().testTag("offers.languages"))
    OutlinedTextField(state.needs, { actions.search(state.languages, it) }, enabled = idle,
        label = { Text(stringResource(R.string.offers_needs)) }, supportingText = { Text(stringResource(R.string.offers_needs_example)) },
        modifier = Modifier.fillMaxWidth().testTag("offers.needs"))
    Button(onClick = actions::suggest, enabled = idle, modifier = Modifier.testTag("offers.suggest")) {
        Text(stringResource(R.string.offers_suggest))
    }
    val suggestions = state.suggestions ?: return
    if (suggestions.isEmpty()) {
        Text(stringResource(R.string.offers_suggested_none), Modifier.testTag("offers.suggested.none").semantics { liveRegion = LiveRegionMode.Polite })
        return
    }
    Text(pluralStringResource(R.plurals.offers_suggested_count, suggestions.size, suggestions.size),
        Modifier.testTag("offers.suggested.count").semantics { liveRegion = LiveRegionMode.Polite })
    if (suggestions.any { it.kind != "resource" }) Text(stringResource(R.string.offers_cannot_ask), Modifier.testTag("offers.cannotAsk"))
    suggestions.forEachIndexed { index, suggestion ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("offers.suggestion")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (suggestion.kind == "resource") suggestion.label else stringResource(
                    if (suggestion.kind == "volunteer") R.string.offers_volunteer else R.string.offers_suggestion_other, index + 1),
                    style = MaterialTheme.typography.titleMedium)
                suggestion.reasons.forEach { Text(reasonText(it)) }
                if (suggestion.kind == "resource") {
                    val open = stringResource(R.string.offers_open_listing)
                    val spoken = "$open: ${suggestion.label}"
                    OutlinedButton(onClick = { actions.listing(suggestion.ref) }, enabled = idle,
                        modifier = Modifier.testTag("offers.listing").semantics { contentDescription = spoken }) { Text(open) }
                }
            }
        }
    }
}

@Composable
private fun reasonText(reason: Reason): String = when (reason.kind) {
    ReasonKind.CATEGORY -> stringResource(R.string.offers_reason_category, stringResource(categoryLabels[reason.value] ?: R.string.category_unknown))
    ReasonKind.RESOURCE_CATEGORY -> stringResource(R.string.offers_reason_resource, stringResource(categoryLabels[reason.value] ?: R.string.category_unknown))
    ReasonKind.AVAILABILITY -> stringResource(R.string.offers_reason_availability, stringResource(statusLabels[reason.value] ?: R.string.status_unknown))
    ReasonKind.DISTANCE -> stringResource(R.string.offers_reason_distance, miles(reason.value.toDouble()))
    ReasonKind.DISTANCE_COUNTY -> stringResource(R.string.offers_reason_distance_county, miles(reason.value.toDouble()))
    ReasonKind.DISTANCE_UNKNOWN -> stringResource(R.string.offers_reason_distance_unknown)
    ReasonKind.LANGUAGES -> stringResource(R.string.offers_reason_languages, reason.value)
    ReasonKind.LANGUAGES_ANY -> stringResource(R.string.offers_reason_languages_any)
    ReasonKind.ACCESS -> stringResource(R.string.offers_reason_needs, reason.value)
    ReasonKind.ACCESS_ANY -> stringResource(R.string.offers_reason_needs_any)
    ReasonKind.VERIFIED -> stringResource(R.string.offers_reason_verified)
    ReasonKind.NOT_VERIFIED -> stringResource(R.string.offers_reason_not_verified)
    ReasonKind.RESOURCE_VERIFIED -> stringResource(R.string.offers_reason_resource_verified)
    ReasonKind.OTHER -> reason.value
}
