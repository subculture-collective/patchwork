package org.example.patchwork.shell.listingreview

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.listing.hoursLines
import org.example.patchwork.shell.listing.shareUrl
import org.example.patchwork.shell.listing.valueLabels
import org.example.patchwork.shell.listing.webLink
import org.example.patchwork.shell.listingeditor.ListingField
import org.example.patchwork.shell.listingeditor.trimmed
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.moderation.DeviceLock
import org.example.patchwork.shell.moderation.Fact
import org.example.patchwork.shell.moderation.Heading
import org.example.patchwork.shell.moderation.Message
import org.example.patchwork.shell.moderation.PhoneLock
import org.example.patchwork.shell.moderation.Question
import org.example.patchwork.shell.moderation.Subheading
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayDate

val listingReviewScreen = MemberScreen("listingReview", R.string.review_title, { it.moderates }) { member ->
    val context = LocalContext.current
    ListingReviewScreen(member, remember(context) { PhoneLock(context) })
}

@Composable
fun ListingReviewScreen(member: Member, lock: DeviceLock, clock: () -> Instant = Instant::now) =
    ReviewScreen(member, lock, clock, listingParts, R.string.review_intro)

@Composable
internal fun ReviewScreen(member: Member, lock: DeviceLock, clock: () -> Instant, parts: List<Part>, @StringRes intro: Int) {
    val context = LocalContext.current
    val model: ListingReviewViewModel = viewModel(key = "review ${parts.first()}") {
        ListingReviewViewModel(member.did, ListingReviewApi(member.api), first = parts.first(), clock = clock)
    }
    val moderates = member.moderates
    LaunchedEffect(model, moderates) { if (moderates) model.start() else model.deny() }
    DisposableEffect(model) { onDispose { if (context.activity()?.isChangingConfigurations != true) model.leave() } }
    SecureWindow()
    val state = model.state
    // Someone may have set up a screen lock in the phone's settings meanwhile.
    var secure by remember(lock) { mutableStateOf(lock.secure) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { secure = lock.secure }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            !moderates || state.denied -> Message(stringResource(R.string.moderation_denied), "review.denied")
            state.open != null -> key(state.open.item.id) { ItemPanel(state.open, state, member, clock(), model, lock, secure) }
            state.service != null -> key(state.service.id) { ServicePanel(state.service, state.facts, clock(), model) }
            else -> ListPanel(state, model, parts, intro)
        }
    }
}

/** A public page, opened in the browser. Nothing is shown to press for an address that is not one. */
@Composable
private fun PageLink(text: String, url: String?, tag: String) {
    val links = LocalUriHandler.current
    val page = url?.let(::webLink)
    if (page == null) Text(text) else TextButton(onClick = { runCatching { links.openUri(page) } }, modifier = Modifier.testTag(tag)) { Text(text) }
}

@Composable
internal fun ListingLink(uri: String, tag: String, name: String = stringResource(R.string.review_view_listing)) =
    PageLink(name, shareUrl(BuildConfig.WEB_ORIGIN, uri), tag)

// ---- The lists

@Composable
private fun ListPanel(state: ReviewState, model: ListingReviewViewModel, parts: List<Part>, @StringRes intro: Int) {
    Text(stringResource(intro))
    ChoiceMenu(state.part, parts, { stringResource(R.string.moderation_filter, stringResource(R.string.review_show), stringResource(it.label)) },
        true, "review.part", model::show)
    Heading(stringResource(state.part.label))
    if (state.part == Part.SERVICES) {
        Text(stringResource(R.string.review_services_help))
        ChoiceMenu(state.decided, listOf(false, true), {
            stringResource(R.string.moderation_filter, stringResource(R.string.review_show),
                stringResource(if (it) R.string.review_services_decided else R.string.review_undecided))
        }, true, "review.decided", model::showDecided)
    }
    if (state.part == Part.SOURCES) {
        Text(stringResource(R.string.source_help))
        ChoiceMenu(state.decided, listOf(false, true), {
            stringResource(R.string.moderation_filter, stringResource(R.string.source_queue),
                stringResource(if (it) R.string.source_resolved else R.string.source_pending))
        }, true, "review.decided", model::showDecided)
    }
    state.part.evidenceHelp?.let { Text(stringResource(it)) }
    val rows = state.list
    RowsStatus(rows, when (state.part) {
        Part.CORRECTIONS -> R.string.review_no_corrections
        Part.CLAIMS -> R.string.review_no_claims
        Part.SERVICES -> R.string.review_no_services
        Part.SOURCES -> R.string.source_empty
        Part.APPLICATIONS -> R.string.evidence_no_applications
        Part.APPEALS -> R.string.evidence_no_appeals
        Part.ADDRESSES -> R.string.evidence_no_addresses
    }, model)
    rows.items?.forEachIndexed { index, item ->
        Placed(rows, index) {
            when (item) {
                is CorrectionItem -> CorrectionBody(item)
                is ClaimItem -> ClaimBody(item)
                is ServiceItem -> ServiceBody(item)
                is SourceItem -> SourceSummary(item)
                is EvidenceItem -> EvidenceSummary(item)
                is FactItem -> Unit
            }
            OpenButton(item, index, model)
        }
    }
    if (rows.page > 1) OutlinedButton(onClick = { model.turn(rows.page - 1) }, enabled = !rows.loading,
        modifier = Modifier.testTag("review.previous")) {
        Text(stringResource(if (state.part == Part.SOURCES) R.string.source_previous else R.string.review_previous))
    }
    if (rows.hasNext) OutlinedButton(onClick = { model.turn(rows.page + 1) }, enabled = !rows.loading,
        modifier = Modifier.testTag("review.next")) {
        Text(stringResource(if (state.part == Part.SOURCES) R.string.source_next else R.string.review_next))
    }
    if (rows.cursor != null) OutlinedButton(onClick = model::more, enabled = !rows.loading, modifier = Modifier.testTag("review.more")) {
        Text(stringResource(R.string.review_more))
    }
}

@Composable
private fun RowsStatus(rows: Rows, @StringRes empty: Int, model: ListingReviewViewModel) {
    OutlinedButton(onClick = model::refresh, enabled = !rows.loading, modifier = Modifier.testTag("review.refresh")) {
        Text(stringResource(if (rows.loading) R.string.moderation_loading else R.string.review_refresh))
    }
    rows.failure?.let {
        Message(stringResource(memberFailureText(it)), "review.failure")
        if (rows.items != null) Text(stringResource(R.string.review_list_old))
    }
    if (rows.items?.isEmpty() == true) {
        if (rows.recorded) Message(stringResource(R.string.review_recorded), "review.recorded")
        Message(stringResource(empty), "review.empty")
    }
}

/** One row. The list returns to the row that was opened, or to the one that took its place. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Placed(rows: Rows, index: Int, content: @Composable ColumnScope.() -> Unit) {
    val here = rows.place?.coerceAtMost(rows.items!!.lastIndex) == index
    val place = remember { BringIntoViewRequester() }
    LaunchedEffect(here, rows.loading) { if (here) place.bringIntoView() }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(place), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (here && rows.recorded) Message(stringResource(R.string.review_recorded), "review.recorded")
        OutlinedCard(Modifier.fillMaxWidth().testTag("review.row.$index")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        }
    }
}

@Composable
private fun OpenButton(item: Item, index: Int, model: ListingReviewViewModel) {
    val text = stringResource(when {
        item is ServiceItem -> R.string.review_inspect
        item is SourceItem && item.status != SourceStatus.PENDING -> R.string.source_open
        else -> R.string.review_open
    })
    val describe = "$text: ${item.title()}"
    Button(onClick = { model.open(item) }, modifier = Modifier.testTag("review.open.$index").semantics { contentDescription = describe }) {
        Text(text)
    }
}

@Composable
internal fun Item.title(): String = when (this) {
    is CorrectionItem -> stringResource(category.label)
    is ClaimItem -> organization
    is ServiceItem -> if (organization == null) name else "$organization · $name"
    is FactItem -> stringResource(field.label)
    is SourceItem -> name
    is EvidenceItem -> evidenceTitle(this)
}

@Composable
private fun CorrectionBody(item: CorrectionItem) {
    Text(item.title(), style = MaterialTheme.typography.titleMedium)
    Fact(R.string.review_status, stringResource(item.status.label))
    Fact(R.string.review_sent, displayDate(item.submittedAt))
    item.recipient?.let {
        Text(stringResource(R.string.review_from_link, it))
        PageLink(stringResource(R.string.review_contact_page), item.recipientUrl, "review.contactPage.${item.id}")
    }
    item.changes.forEach { (field, value) ->
        Fact(field.reviewLabel, value.ifBlank { stringResource(R.string.corrections_removed) })
    }
    if (item.explanation.isNotBlank()) Text(item.explanation)
    item.source?.let { PageLink(stringResource(R.string.review_source, it), it, "review.source.${item.id}") }
    item.response?.let { Fact(R.string.review_earlier_response, it) }
    ListingLink(item.listing, "review.listing.${item.id}")
}

@Composable
private fun ClaimBody(item: ClaimItem) {
    Text(item.title(), style = MaterialTheme.typography.titleMedium)
    Fact(R.string.review_status, stringResource(item.status.label))
    Fact(R.string.review_sent, displayDate(item.submittedAt))
    Fact(R.string.review_applicant, item.applicant)
    Fact(R.string.review_claim_evidence, item.evidence)
    item.reason?.let { Fact(R.string.review_claim_reason, it) }
    ListingLink(item.listing, "review.listing.${item.id}")
}

@Composable
private fun ServiceBody(item: ServiceItem) {
    Text(item.title(), style = MaterialTheme.typography.titleMedium)
    ServiceFacts(item)
}

@Composable
private fun ServiceFacts(item: ServiceItem) {
    item.expiresAt?.let { Text(stringResource(R.string.review_first_expiry, displayDate(it))) }
    item.listing?.let { ListingLink(it, "review.listing.${item.id}", stringResource(R.string.review_service_listing, item.listingName ?: it)) }
}

// ---- One service and what is recorded about it

@Composable
private fun ServicePanel(service: ServiceItem, rows: Rows, now: Instant, model: ListingReviewViewModel) {
    BackHandler(onBack = model::close)
    BackToList(if (model.state.part == Part.SERVICES) R.string.review_back_services else R.string.review_back, true, rows.place == null, model)
    Heading(service.title())
    ServiceFacts(service)
    Text(stringResource(R.string.review_facts_help))
    RowsStatus(rows, R.string.review_no_facts, model)
    val facts = rows.items.orEmpty().filterIsInstance<FactItem>()
    facts.forEachIndexed { index, fact ->
        Placed(rows, index) {
            FactBody(fact, now)
            OpenButton(fact, index, model)
        }
    }
    val missing = (FactField.entries - FactField.NAME - FactField.UNKNOWN).filter { field -> facts.none { it.field == field } }
    if (facts.isNotEmpty() && missing.isNotEmpty()) {
        val names = missing.map { stringResource(it.label) }.joinToString()
        Text(stringResource(R.string.review_missing, names), Modifier.testTag("review.missing"))
    }
}

@Composable
private fun FactBody(fact: FactItem, now: Instant) {
    Text(stringResource(R.string.review_fact_title, fact.title(), stringResource(when {
        fact.status == ReviewStatus.UNKNOWN || fact.conflict == Conflict.UNKNOWN -> R.string.moderation_unknown
        fact.conflict == Conflict.OPEN -> R.string.review_conflict_open
        fact.current -> R.string.review_current
        fact.status == ReviewStatus.PENDING && fact.refusal(FactChoice.ACCEPT, now) == null -> R.string.review_undecided
        else -> R.string.review_not_current
    })), Modifier.testTag("review.fact.${fact.id}"), style = MaterialTheme.typography.titleMedium)
    FactLines(fact)
    fact.excerpt?.let { Text(stringResource(R.string.review_quote, it), style = MaterialTheme.typography.bodyMedium) }
    PageLink(stringResource(R.string.review_source, fact.sourceName), fact.sourceUrl, "review.source.${fact.id}")
    Fact(R.string.review_expires, fact.expiresAt?.let { displayDate(it) } ?: stringResource(R.string.review_no_date))
    Fact(R.string.review_confirmed, fact.confirmedAt?.let { displayDate(it) } ?: stringResource(R.string.review_no_date))
    Fact(R.string.review_observed, displayDate(fact.observedAt))
    Text(when (fact.collector.kind) {
        CollectorKind.YOU -> stringResource(R.string.review_collected_you)
        CollectorKind.ACCOUNT -> stringResource(R.string.review_collected_account)
        CollectorKind.SOURCE -> stringResource(R.string.review_collected_source, fact.collector.name.orEmpty())
        CollectorKind.UNKNOWN -> stringResource(R.string.review_collected_unknown)
    }, Modifier.testTag("review.collector.${fact.id}"))
    Fact(R.string.review_review, stringResource(fact.status.label))
    Fact(R.string.review_conflict, stringResource(fact.conflict.label))
    fact.review?.let { review ->
        Text(stringResource(R.string.review_last_decision, stringResource(review.choice.label), displayDate(review.at)))
        review.reason?.let { Fact(R.string.moderation_reason_given, it) }
    }
}

@Composable
private fun FactLines(fact: FactItem) {
    when (val value = fact.value) {
        null -> Text(stringResource(R.string.review_unreadable), Modifier.testTag("review.unreadable.${fact.id}"))
        is FactValue.Opening -> {
            Text(value.hours.zoneName)
            hoursLines(value.hours).forEach { Text(it) }
        }
        is FactValue.Words -> if (value.lines.isEmpty()) Text(stringResource(R.string.review_nothing_listed)) else value.lines.forEach { line ->
            val label = valueLabels[line]?.takeIf { fact.field == FactField.DELIVERY || fact.field == FactField.APPOINTMENT }
            Text(label?.let { stringResource(it) } ?: line)
        }
    }
}

// ---- One item and the decision about it

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BackToList(@StringRes text: Int, enabled: Boolean, jump: Boolean, model: ListingReviewViewModel) {
    // The list may have been scrolled far down.
    val top = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) { if (jump) top.bringIntoView() }
    TextButton(onClick = model::close, enabled = enabled, modifier = Modifier.bringIntoViewRequester(top).testTag("review.close")) {
        Text(stringResource(text))
    }
}

@Composable
private fun ItemPanel(open: OpenItem, state: ReviewState, member: Member, now: Instant, model: ListingReviewViewModel, lock: DeviceLock,
    secure: Boolean) {
    BackHandler(onBack = model::close)
    val files = if (open.item is ApplicationItem) evidenceFiles(member) else null
    files?.state?.shown?.let { return EvidenceFile(it, files) }
    BackToList(when {
        state.under != null -> R.string.evidence_back
        state.service != null -> R.string.review_back_facts
        else -> R.string.review_back
    }, true, true, model)
    if (open.recorded) Message(stringResource(R.string.evidence_file_recorded), "review.recorded")
    if (open.loading) Message(stringResource(R.string.moderation_loading), "review.item.loading")
    ItemMessage(open, model, lock)
    open.failure?.let { Message(stringResource(memberFailureText(it)), "review.item.failure") }
    if (open.gone) Message(stringResource(R.string.review_gone), "review.gone")
    val item = open.item
    state.service?.let { Text(it.title()) }
    when (item) {
        is CorrectionItem -> CorrectionBody(item)
        is ClaimItem -> ClaimBody(item)
        is FactItem -> FactBody(item, now)
        is SourceItem -> SourceBody(item, !open.sending, model::inspect)
        is ApplicationItem -> ApplicationBody(item, files!!, open.ready && !open.asking && item.applicant != member.did, model::review)
        is EvidenceItem -> EvidenceBody(item)
        is ServiceItem -> Unit
    }
    OutlinedButton(onClick = model::lookAgain, enabled = !open.loading && !open.sending, modifier = Modifier.testTag("review.look")) {
        Text(stringResource(R.string.review_look_again))
    }
    if (!open.gone) DecisionForm(open, item, item.choices(member.did, now), member.did, now, model, secure)
    if (open.asking) ItemQuestion(open, item, model, lock)
}

@Composable
private fun ItemMessage(open: OpenItem, model: ListingReviewViewModel, lock: DeviceLock) {
    val notice = open.notice ?: return
    Message(stringResource(when (notice) {
        ReviewNotice.CHANGED -> R.string.review_changed
        ReviewNotice.UNSURE -> R.string.review_unsure
        ReviewNotice.UNANSWERED -> R.string.review_unanswered
        ReviewNotice.NOT_YET -> R.string.review_not_yet
        ReviewNotice.HELD -> R.string.evidence_held
        ReviewNotice.REFUSED -> R.string.moderation_refused
        ReviewNotice.NO_SCREEN_LOCK -> R.string.review_no_lock
        ReviewNotice.NOT_UNLOCKED -> R.string.moderation_not_unlocked
    }), "review.notice.$notice")
    open.refusal?.let { Message(stringResource(refusalText(it, open.item)), "review.refusal") }
    if (open.unanswered != null) Button(onClick = { model.sendAgain(lock) }, enabled = !open.sending && !open.loading,
        modifier = Modifier.testTag("review.sendAgain")) { Text(stringResource(R.string.moderation_send_again)) }
}

@StringRes
private fun refusalText(code: String, item: Item): Int = when (code) {
    "INDEPENDENT_REVIEW_REQUIRED" -> independentText(item)
    "ORGANIZATION_MANAGER_REQUIRED" -> R.string.review_refused_manager
    "ORGANIZATION_VERIFICATION_REQUIRED" -> R.string.review_refused_verification
    "RESOURCE_ALREADY_CLAIMED" -> R.string.review_refused_claimed
    "RESOURCE_REVISION_CONFLICT" -> R.string.review_refused_listing_changed
    "DIRECTORY_DECISION_NOT_ALLOWED" -> R.string.review_refused_not_allowed
    "INVALID_CORRECTION", "CORRECTION_EVIDENCE_REQUIRED" -> R.string.corrections_invalid
    "CORRECTION_NOT_FOUND", "CLAIM_NOT_FOUND", "DIRECTORY_ASSERTION_NOT_FOUND", "REFRESH_CANDIDATE_NOT_FOUND",
    "VERIFICATION_APPLICATION_NOT_FOUND", "VERIFICATION_APPEAL_NOT_FOUND", "EXACT_ADDRESS_REQUEST_NOT_FOUND" -> R.string.review_gone
    "ATTACHMENT_NOT_FOUND" -> R.string.attachments_gone
    "CONFIDENTIAL_EXACT_ADDRESS_FORBIDDEN" -> R.string.evidence_confidential
    "REFRESH_RESOURCE_MISSING" -> R.string.source_refused_missing
    "REFRESH_CONTACT_SCOPE_CHANGED" -> R.string.source_refused_scope
    "REFRESH_EVIDENCE_MISMATCH" -> R.string.source_refused_evidence
    "REFRESH_OWNERSHIP_CONFLICT" -> R.string.source_refused_ownership
    "REFRESH_REVISION_CONFLICT", "REFRESH_CONTACT_CONFLICT" -> R.string.source_refused_listing
    "REFRESH_PROFILE_CONFLICT" -> R.string.source_refused_profile
    "REFRESH_CORRECTION_CONFLICT" -> R.string.source_refused_correction
    else -> memberFailureText(code)
}

@StringRes
private fun independentText(item: Item) = when (item) {
    is CorrectionItem -> R.string.review_independent_correction
    is ClaimItem -> R.string.review_independent_claim
    is EvidenceItem -> R.string.evidence_independent
    else -> R.string.review_independent_fact
}

@Composable
private fun DecisionForm(open: OpenItem, item: Item, choices: List<Choice>, did: String, now: Instant, model: ListingReviewViewModel,
    secure: Boolean) {
    Subheading(R.string.review_decide)
    if (item is FactItem) {
        if (!item.own) when (item.refusal(FactChoice.ACCEPT, now)) {
            FactRefusal.CONFLICT_OPEN -> Text(stringResource(R.string.review_accept_after_conflict), Modifier.testTag("review.acceptNote"))
            FactRefusal.NOT_CONFIRMED, FactRefusal.NOT_CURRENT ->
                Text(stringResource(R.string.review_accept_blocked), Modifier.testTag("review.acceptNote"))
            else -> Unit
        }
    }
    if (item is CorrectionItem && !item.readable) Text(stringResource(R.string.review_change_unreadable), Modifier.testTag("review.changeUnreadable"))
    if (item is SourceItem) SourceApplyNote(item)
    if (item is AddressItem && item.confidential) Text(stringResource(R.string.evidence_confidential), Modifier.testTag("review.confidential"))
    if (choices.isEmpty()) {
        Text(stringResource(when {
            item is EvidenceItem && item.applicant == did -> R.string.evidence_own
            item is ClaimItem && item.ownedBy(did) -> R.string.review_independent_claim
            item is FactItem && item.own -> R.string.review_independent_fact
            item is ClaimItem && item.status != ClaimStatus.UNKNOWN -> R.string.review_claim_closed
            item is SourceItem && item.status != SourceStatus.PENDING && item.status != SourceStatus.UNKNOWN -> R.string.source_closed
            else -> R.string.review_use_web
        }), Modifier.testTag("review.noChoices"))
        return
    }
    if (!secure && open.notice != ReviewNotice.NO_SCREEN_LOCK) Text(stringResource(R.string.review_no_lock), Modifier.testTag("review.noLock"))
    val writing = !open.sending && open.unanswered == null
    val choice = open.choice?.takeIf { it in choices }
    ChoiceMenu(choice, choices, {
        stringResource(R.string.moderation_filter, stringResource(R.string.review_decision),
            stringResource(it?.label ?: R.string.review_choose))
    }, writing, "review.choice", model::choose)
    if (choice == CorrectionChoice.APPLY && item is CorrectionItem) ChangeForm(open, item, writing, model)
    // No rememberSaveable: what is written here is private.
    val length = open.reason.trimmed().length
    if (choice == SourceChoice.APPLY) Text(stringResource(R.string.source_no_reason), Modifier.testTag("review.noReason"))
    else OutlinedTextField(open.reason, model::edit, enabled = writing, minLines = 2,
        label = { Text(stringResource(when (item) {
            is CorrectionItem -> R.string.review_response
            is SourceItem -> R.string.source_reason
            is AppealItem -> R.string.evidence_answer
            is AddressItem -> R.string.evidence_shown_reason
            is EvidenceItem -> R.string.evidence_reason
            else -> R.string.review_reason
        })) },
        isError = open.reason.isNotEmpty() && length !in item.reasonLength,
        supportingText = { Text(stringResource(R.string.corrections_explanation_limit, item.reasonLength.first, item.reasonLength.last)) },
        modifier = Modifier.fillMaxWidth().testTag("review.reason"))
    Button(onClick = model::ask, enabled = open.ready && choice != null && open.complete, modifier = Modifier.testTag("review.save")) {
        Text(stringResource(R.string.review_save))
    }
}

/** What an applied correction puts on the public listing. */
@Composable
private fun ChangeForm(open: OpenItem, item: CorrectionItem, writing: Boolean, model: ListingReviewViewModel) {
    val change = open.change
    OutlinedButton(onClick = model::loadListing, enabled = open.ready && !change.loading, modifier = Modifier.testTag("review.loadListing")) {
        Text(stringResource(if (change.loading) R.string.moderation_loading else R.string.review_load_listing))
    }
    change.failure?.let { Message(stringResource(memberFailureText(it)), "review.listing.failure") }
    change.listing?.let { listing ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("review.published")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.review_published), style = MaterialTheme.typography.titleSmall)
                ListingField.entries.forEach { Fact(it.reviewLabel, listing.details[it].orEmpty().ifEmpty { stringResource(R.string.review_no_date) }) }
            }
        }
    }
    if (item.changes.isEmpty()) ChoiceMenu(change.field, ListingField.entries, {
        stringResource(R.string.moderation_filter, stringResource(R.string.review_field), stringResource(it.reviewLabel))
    }, writing, "review.field", model::editField)
    change.fields(item).forEach { field ->
        val value = change.values[field].orEmpty()
        val limit = field.limit ?: 2000
        val wrong = value.isNotEmpty() && !change.valid(field)
        OutlinedTextField(value, { model.editValue(field, it) }, enabled = writing, isError = wrong,
            label = { Text(stringResource(if (item.changes.isEmpty()) R.string.review_replacement else field.reviewLabel)) },
            supportingText = {
                Text(if (wrong && field == ListingField.WEBSITE && value.trimmed().length <= limit) stringResource(R.string.corrections_source_invalid)
                    else stringResource(R.string.review_limit, limit))
            },
            modifier = Modifier.fillMaxWidth().testTag("review.value.$field"))
    }
    OutlinedTextField(change.source, model::editSource, enabled = writing, singleLine = true,
        isError = change.source.isNotBlank() && !change.sourceValid(item),
        label = { Text(stringResource(if (item.fromProvider) R.string.corrections_source else R.string.review_verified_source)) },
        supportingText = { Text(stringResource(R.string.corrections_source_invalid)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("review.sourceUrl"))
}

@Composable
private fun ItemQuestion(open: OpenItem, item: Item, model: ListingReviewViewModel, lock: DeviceLock) {
    val choice = open.choice ?: return
    Question(R.string.moderation_question, "review.question", R.string.review_save, open.sending, model::cancel, { model.confirm(lock) }) {
        Text(stringResource(choice.label), Modifier.testTag("review.question.choice"), style = MaterialTheme.typography.titleMedium)
        Text(item.title(), style = MaterialTheme.typography.titleSmall)
        if (item is FactItem) FactLines(item)
        if (item is AddressItem) AddressLines(item)
        Text(stringResource(choice.effect(item)), Modifier.testTag("review.question.effect"))
        if (choice == CorrectionChoice.APPLY && item is CorrectionItem) open.change.fields(item).forEach { field ->
            val nothing = stringResource(R.string.corrections_removed)
            Text(stringResource(R.string.moderation_change, stringResource(field.reviewLabel),
                open.change.listing?.details?.get(field).orEmpty(), open.change.values[field].orEmpty().trimmed().ifEmpty { nothing }))
        }
        if (choice == SourceChoice.APPLY && item is SourceItem) SourceEffect(item)
        else Fact(if (item is CorrectionItem) R.string.review_your_response else R.string.moderation_reason_given, open.reason.trimmed())
    }
}

// ---- Words

@get:StringRes
private val Part.label get() = when (this) {
    Part.CORRECTIONS -> R.string.review_corrections
    Part.CLAIMS -> R.string.review_claims
    Part.SERVICES -> R.string.review_services
    Part.SOURCES -> R.string.source_title
    Part.APPLICATIONS -> R.string.evidence_applications
    Part.APPEALS -> R.string.evidence_appeals
    Part.ADDRESSES -> R.string.evidence_addresses
}

@get:StringRes
private val CorrectionCategory.label get() = when (this) {
    CorrectionCategory.CONTACT -> R.string.corrections_category_contact
    CorrectionCategory.HOURS -> R.string.corrections_category_hours
    CorrectionCategory.ACCESS -> R.string.corrections_category_access
    CorrectionCategory.CLOSURE -> R.string.corrections_category_closure
    CorrectionCategory.OTHER -> R.string.corrections_category_other
    CorrectionCategory.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val CorrectionStatus.label get() = when (this) {
    CorrectionStatus.PENDING -> R.string.corrections_status_pending
    CorrectionStatus.NEEDS_INFORMATION -> R.string.corrections_status_needs_information
    CorrectionStatus.UNKNOWN -> R.string.corrections_status_unknown
}

@get:StringRes
private val ClaimStatus.label get() = when (this) {
    ClaimStatus.PENDING -> R.string.review_claim_pending
    ClaimStatus.APPROVED -> R.string.review_claim_approved
    ClaimStatus.DENIED -> R.string.review_claim_denied
    ClaimStatus.REVOKED -> R.string.review_claim_revoked
    ClaimStatus.UNKNOWN -> R.string.corrections_status_unknown
}

@get:StringRes
private val ReviewStatus.label get() = when (this) {
    ReviewStatus.PENDING -> R.string.review_state_pending
    ReviewStatus.REVIEWED -> R.string.review_state_reviewed
    ReviewStatus.REJECTED -> R.string.review_state_rejected
    ReviewStatus.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val Conflict.label get() = when (this) {
    Conflict.NONE -> R.string.review_conflict_state_none
    Conflict.OPEN -> R.string.review_conflict_state_open
    Conflict.RESOLVED -> R.string.review_conflict_state_resolved
    Conflict.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val FactField.label get() = when (this) {
    FactField.NAME -> R.string.review_field_name
    FactField.DELIVERY -> R.string.review_field_delivery
    FactField.HOURS -> R.string.review_field_hours
    FactField.SERVICE_AREA -> R.string.review_field_service_area
    FactField.ELIGIBILITY -> R.string.review_field_eligibility
    FactField.ELIGIBILITY_NOTES -> R.string.review_field_requirements
    FactField.COST -> R.string.review_field_cost
    FactField.LANGUAGES -> R.string.review_field_languages
    FactField.ACCESSIBILITY -> R.string.review_field_accessibility
    FactField.DOCUMENTS -> R.string.review_field_documents
    FactField.APPOINTMENT -> R.string.review_field_appointment
    FactField.APPLICATION_URL -> R.string.review_field_application
    FactField.UNKNOWN -> R.string.moderation_unknown
}

@get:StringRes
private val ListingField.reviewLabel get() = when (this) {
    ListingField.NAME -> R.string.corrections_field_name
    ListingField.HOURS -> R.string.corrections_field_hours
    ListingField.REQUIREMENTS -> R.string.corrections_field_access
    ListingField.WEBSITE -> R.string.corrections_field_url
    ListingField.PHONE -> R.string.corrections_field_phone
}

@get:StringRes
private val Choice.label get() = when (this) {
    CorrectionChoice.ASK -> R.string.corrections_status_needs_information
    CorrectionChoice.APPLY -> R.string.corrections_status_applied
    CorrectionChoice.DENY -> R.string.corrections_status_denied
    CorrectionChoice.DUPLICATE -> R.string.corrections_status_duplicate
    ClaimChoice.APPROVE -> R.string.review_claim_approve
    ClaimChoice.DENY -> R.string.review_claim_deny
    ClaimChoice.REVOKE -> R.string.review_claim_revoke
    FactChoice.ACCEPT -> R.string.review_fact_accept
    FactChoice.REJECT -> R.string.review_fact_reject
    FactChoice.FLAG -> R.string.review_fact_flag
    FactChoice.RESOLVE -> R.string.review_fact_resolve
    FactChoice.UNKNOWN -> R.string.moderation_unknown
    SourceChoice.APPLY -> R.string.source_apply
    SourceChoice.DISMISS -> R.string.source_dismiss
    is EvidenceChoice -> evidenceLabel(this)
}

@StringRes
private fun Choice.effect(item: Item) = when (this) {
    CorrectionChoice.ASK -> R.string.review_ask_effect
    CorrectionChoice.APPLY -> R.string.review_apply_effect
    CorrectionChoice.DENY, CorrectionChoice.DUPLICATE -> R.string.review_close_effect
    ClaimChoice.APPROVE -> R.string.review_approve_effect
    ClaimChoice.DENY -> R.string.review_deny_effect
    ClaimChoice.REVOKE -> R.string.review_revoke_effect
    is FactChoice -> R.string.review_fact_effect
    SourceChoice.APPLY -> R.string.source_apply_effect
    SourceChoice.DISMISS -> R.string.source_dismiss_effect
    is EvidenceChoice -> evidenceEffect(this, item)
}
