package org.example.patchwork.shell.listingreview

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import org.example.patchwork.shell.R
import org.example.patchwork.shell.attachments.Announced
import org.example.patchwork.shell.attachments.Attachment
import org.example.patchwork.shell.attachments.AttachmentsApi
import org.example.patchwork.shell.attachments.AttachmentsViewModel
import org.example.patchwork.shell.attachments.FileStatus
import org.example.patchwork.shell.attachments.OpenedFile
import org.example.patchwork.shell.attachments.ShownFile
import org.example.patchwork.shell.attachments.VERIFICATION_EVIDENCE
import org.example.patchwork.shell.attachments.openFile
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.moderation.DeviceLock
import org.example.patchwork.shell.moderation.Fact
import org.example.patchwork.shell.moderation.PhoneLock
import org.example.patchwork.shell.moderation.Subheading
import org.example.patchwork.shell.ui.activity
import org.example.patchwork.shell.ui.displayDate
import org.example.patchwork.shell.verification.Subject
import org.example.patchwork.shell.verification.statusName
import org.example.patchwork.shell.verification.subjectName

val evidenceReviewScreen = MemberScreen("evidenceReview", R.string.evidence_title, { it.moderates }) { member ->
    val context = LocalContext.current
    EvidenceReviewScreen(member, remember(context) { PhoneLock(context) })
}

/** Applications, appeals and exact addresses, with the lists, the unlock and the decisions of the listing review. */
@Composable
fun EvidenceReviewScreen(member: Member, lock: DeviceLock, clock: () -> Instant = Instant::now) =
    ReviewScreen(member, lock, clock, evidenceParts, R.string.evidence_intro)

/** One row of a list, and the top of the open case. An exact address is never here. */
@Composable
internal fun EvidenceSummary(item: EvidenceItem) {
    Text(item.title(), style = MaterialTheme.typography.titleMedium)
    Fact(R.string.review_status, when (item) {
        is ApplicationItem -> statusName(item.status.wire)
        is AppealItem -> statusName(item.status.wire)
        is AddressItem -> statusName(item.status.wire)
        is FileItem -> stringResource(item.status.label)
    })
    Fact(R.string.review_applicant, item.applicant)
    when (item) {
        is ApplicationItem -> {
            Fact(R.string.review_sent, displayDate(item.submittedAt))
            if (item.status == ApplicationStatus.APPROVED) item.expiresAt?.let { Text(stringResource(R.string.verification_expires, displayDate(it))) }
            when (item.subject) {
                Subject.RESOURCE -> ListingLink(item.about, "review.listing.${item.id}")
                Subject.ORGANIZATION -> Fact(R.string.evidence_organization, item.about)
                else -> Unit
            }
        }
        is AppealItem -> Fact(R.string.review_sent, displayDate(item.submittedAt))
        is AddressItem -> {
            Fact(R.string.review_sent, displayDate(item.submittedAt))
            if (item.confidential) Text(stringResource(R.string.evidence_confidential_mark))
            ListingLink(item.listing, "review.listing.${item.id}")
        }
        is FileItem -> Unit
    }
}

@Composable
internal fun EvidenceBody(item: EvidenceItem) {
    EvidenceSummary(item)
    if (item is AppealItem) {
        Fact(R.string.evidence_appeal_reason, item.reason)
        Fact(R.string.evidence_application, item.application)
        Text(stringResource(R.string.evidence_appeal_help))
    }
    if (item is AddressItem) AddressLines(item)
}

@Composable
internal fun AddressLines(item: AddressItem) {
    val address = item.address ?: return
    Column(Modifier.testTag("review.address")) {
        Fact(R.string.verification_street, address.street)
        Fact(R.string.verification_latitude, address.latitude.toString())
        Fact(R.string.verification_longitude, address.longitude.toString())
    }
}

@Composable
internal fun ApplicationBody(item: ApplicationItem, files: AttachmentsViewModel, reviewing: Boolean, review: (FileItem) -> Unit) {
    EvidenceSummary(item)
    Subheading(R.string.evidence_heading)
    if (item.evidence.isEmpty()) Text(stringResource(R.string.evidence_none))
    files.state.notice?.let { Announced(it, "review.file.notice") }
    if (files.state.busy) Announced(R.string.evidence_opening, "review.file.opening")
    item.evidence.forEachIndexed { index, evidence ->
        OutlinedCard(Modifier.fillMaxWidth().testTag("review.evidence.$index")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(evidence.label, style = MaterialTheme.typography.titleSmall)
                Fact(R.string.evidence_kind, stringResource(evidence.kind.label))
                evidence.issuer?.let { Fact(R.string.evidence_issuer, it) }
                evidence.issuedOn?.let { Fact(R.string.evidence_issued, displayDate("${it}T00:00:00Z", utcDay = true)) }
                evidence.notes?.let { Fact(R.string.evidence_notes, it) }
                val file = evidence.file
                if (file == null) Text(stringResource(R.string.evidence_no_file)) else {
                    Fact(R.string.evidence_file, stringResource(file.status.label))
                    if (file.status == FileStatus.READY) Button(onClick = { files.open(Attachment(file.id, file.label, 0, file.status)) },
                        enabled = !files.state.busy, modifier = Modifier.testTag("review.file.open.$index")) {
                        Text(stringResource(R.string.attachments_open, file.label))
                    }
                    if (file.possible().isNotEmpty()) OutlinedButton(onClick = { review(file) }, enabled = reviewing,
                        modifier = Modifier.testTag("review.file.$index")) { Text(stringResource(R.string.evidence_review_file, file.label)) }
                }
            }
        }
    }
}

// ---- One file, in memory only while it is open

/** Opens files for the application on the screen. Whatever is open goes when that application does. */
@Composable
internal fun evidenceFiles(member: Member): AttachmentsViewModel {
    val context = LocalContext.current
    val app = context.applicationContext
    val model: AttachmentsViewModel = viewModel(key = "review files") {
        AttachmentsViewModel(AttachmentsApi(member.api), null, { openFile(app, it) }, purpose = VERIFICATION_EVIDENCE, listed = false)
    }
    DisposableEffect(model) { onDispose { if (context.activity()?.isChangingConfigurations != true) model.closeFile() } }
    BackHandler(enabled = model.state.shown != null, onBack = model::closeFile)
    return model
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun EvidenceFile(shown: ShownFile, files: AttachmentsViewModel) {
    val top = remember { BringIntoViewRequester() }
    LaunchedEffect(shown.file) { top.bringIntoView() }
    Text(stringResource(R.string.evidence_file_help), Modifier.bringIntoViewRequester(top))
    files.state.notice?.let { Announced(it, "review.file.notice") }
    OpenedFile(shown, !files.state.busy, files)
}

// ---- Words

@Composable
internal fun evidenceTitle(item: EvidenceItem): String = when (item) {
    is ApplicationItem -> subjectName(item.subject)
    is AppealItem -> stringResource(R.string.evidence_appeal)
    is AddressItem -> stringResource(R.string.evidence_address)
    is FileItem -> item.label
}

@get:StringRes
internal val Part.evidenceHelp get() = when (this) {
    Part.APPLICATIONS -> R.string.evidence_applications_help
    Part.ADDRESSES -> R.string.evidence_addresses_help
    else -> null
}

@get:StringRes
private val EvidenceKind.label get() = when (this) {
    EvidenceKind.IDENTITY -> R.string.evidence_kind_identity
    EvidenceKind.REGISTRATION -> R.string.evidence_kind_registration
    EvidenceKind.AUTHORIZATION -> R.string.evidence_kind_authorization
    EvidenceKind.COMMUNITY -> R.string.evidence_kind_community
    EvidenceKind.TRAINING -> R.string.evidence_kind_training
    EvidenceKind.OTHER -> R.string.evidence_kind_other
    EvidenceKind.UNKNOWN -> R.string.moderation_unknown
}

@StringRes
internal fun evidenceLabel(choice: EvidenceChoice) = when (choice) {
    ApplicationChoice.APPROVE -> R.string.evidence_approve
    ApplicationChoice.DENY -> R.string.evidence_deny
    ApplicationChoice.RENEW -> R.string.evidence_renew
    ApplicationChoice.REVOKE -> R.string.evidence_revoke
    AppealChoice.UPHOLD -> R.string.evidence_uphold
    AppealChoice.DENY -> R.string.evidence_deny_appeal
    AddressChoice.APPROVE -> R.string.evidence_approve_address
    AddressChoice.REJECT -> R.string.evidence_reject_address
    FileChoice.QUARANTINE -> R.string.evidence_quarantine
    FileChoice.RESCAN -> R.string.evidence_rescan
    FileChoice.DELETE -> R.string.evidence_delete
}

/** What the decision does. Taking an approval away differs for a person, an organization and a listing. */
@StringRes
internal fun evidenceEffect(choice: EvidenceChoice, item: Item) = when (choice) {
    ApplicationChoice.APPROVE -> R.string.evidence_approve_effect
    ApplicationChoice.DENY -> R.string.evidence_deny_effect
    ApplicationChoice.RENEW -> R.string.evidence_renew_effect
    ApplicationChoice.REVOKE -> when ((item as? ApplicationItem)?.subject) {
        Subject.ORGANIZATION -> R.string.evidence_revoke_organization
        Subject.RESOURCE -> R.string.evidence_revoke_listing
        else -> R.string.evidence_revoke_volunteer
    }
    AppealChoice.UPHOLD -> R.string.evidence_uphold_effect
    AppealChoice.DENY -> R.string.evidence_deny_appeal_effect
    AddressChoice.APPROVE -> R.string.evidence_approve_address_effect
    AddressChoice.REJECT -> R.string.evidence_reject_address_effect
    FileChoice.QUARANTINE -> R.string.evidence_quarantine_effect
    FileChoice.RESCAN -> R.string.evidence_rescan_effect
    FileChoice.DELETE -> R.string.evidence_delete_effect
}
