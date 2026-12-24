package org.example.patchwork.shell.outcomes

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.home.CrisisLines
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.CheckRow
import org.example.patchwork.shell.ui.ChoiceMenu
import org.example.patchwork.shell.ui.displayTime

/**
 * The outcome part of a completed connection's screen. It reads again whenever [screenRead] changes,
 * which is each time the screen around it has read. Outside a member's screen it shows nothing.
 */
@Composable
fun OutcomeSection(connectionId: String, screenRead: Any) {
    val member = LocalViewModelStoreOwner.current as? Member ?: return
    val model: OutcomesViewModel = viewModel { OutcomesViewModel(OutcomesApi(member.api)) }
    LaunchedEffect(model, connectionId, screenRead) { model.reload() }
    OutcomePanel(connectionId, model.state, model)
}

private val outcomeNames = mapOf(Outcome.SUCCESSFUL to R.string.outcomes_successful,
    Outcome.PARTIALLY to R.string.outcomes_partially, Outcome.UNSUCCESSFUL to R.string.outcomes_unsuccessful,
    Outcome.NO_RESPONSE to R.string.outcomes_no_response, Outcome.CANCELLED to R.string.outcomes_cancelled)
private val ratings = (1..5).toList()

@Composable
private fun name(outcome: Outcome) = stringResource(outcomeNames.getValue(outcome))

@Composable
fun OutcomePanel(connectionId: String, state: OutcomesState, actions: OutcomeActions) {
    Column(Modifier.fillMaxWidth().testTag("outcomes.section"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.notice?.takeIf { it.connectionId == connectionId }?.let { Status(it.text, "outcomes.notice") }
        if (state.sending == connectionId) Status(R.string.outcomes_saving, "outcomes.saving")
        val records = state.records
        if (records == null) {
            if (state.loading) Status(R.string.outcomes_loading, "outcomes.loading")
            state.loadFailure?.let {
                Status(it, "outcomes.error")
                OutlinedButton(onClick = actions::reload, modifier = Modifier.testTag("outcomes.retry")) {
                    Text(stringResource(R.string.outcomes_retry))
                }
            }
        } else {
            val record = records.find { it.connectionId == connectionId }
            if (record != null) Recorded(record) else Form(connectionId, state, actions)
        }
    }
}

@Composable
private fun Status(@StringRes text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Heading(@StringRes text: Int) {
    Text(stringResource(text), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

/** Where to turn when someone is unsafe. A flag on its own brings no help. */
@Composable
private fun Help() {
    Text(stringResource(R.string.outcomes_not_emergency), Modifier.testTag("outcomes.help"))
    CrisisLines()
}

@Composable
private fun Recorded(record: Feedback) {
    Heading(R.string.outcomes_yours)
    Text(stringResource(R.string.outcomes_outcome_is,
        record.outcome?.let { name(it) } ?: stringResource(R.string.status_unknown)), Modifier.testTag("outcomes.outcomeIs"))
    Text(stringResource(R.string.outcomes_rating_is, record.rating), Modifier.testTag("outcomes.ratingIs"))
    record.comment?.let { Text(stringResource(R.string.outcomes_comment_is, it), Modifier.testTag("outcomes.commentIs")) }
    Text(stringResource(R.string.outcomes_recorded_on, displayTime(record.submittedAt)))
    Text(stringResource(R.string.outcomes_readers), Modifier.testTag("outcomes.readers"))
    if (record.unsafe) {
        Text(stringResource(R.string.outcomes_flagged), Modifier.testTag("outcomes.flagged"))
        Help()
    }
}

@Composable
private fun Form(connectionId: String, state: OutcomesState, actions: OutcomeActions) {
    val idle = state.sending == null
    val draft = state.drafts[connectionId] ?: Draft()
    fun edit(next: Draft) = actions.edit(connectionId, next)
    Heading(R.string.outcomes_record)
    Text(stringResource(R.string.outcomes_once), Modifier.testTag("outcomes.once"))
    Text(stringResource(R.string.outcomes_readers), Modifier.testTag("outcomes.readers"))
    Text(stringResource(R.string.outcomes_outcome))
    ChoiceMenu<Outcome?>(draft.outcome, Outcome.entries,
        { it?.let { chosen -> name(chosen) } ?: stringResource(R.string.outcomes_choose_outcome) },
        idle, "outcomes.outcome") { edit(draft.copy(outcome = it)) }
    Text(stringResource(R.string.outcomes_rating))
    ChoiceMenu<Int?>(draft.rating, ratings,
        { it?.let { chosen -> stringResource(R.string.outcomes_of_five, chosen) }
            ?: stringResource(R.string.outcomes_choose_rating) },
        idle, "outcomes.rating") { edit(draft.copy(rating = it)) }
    val long = draft.comment.trim().length > MAX_COMMENT
    OutlinedTextField(draft.comment, { edit(draft.copy(comment = it)) },
        Modifier.fillMaxWidth().testTag("outcomes.comment"), enabled = idle, minLines = 3, isError = long,
        label = { Text(stringResource(R.string.outcomes_comment)) },
        supportingText = { Text(stringResource(R.string.outcomes_comment_limit, MAX_COMMENT)) })
    CheckRow(stringResource(R.string.outcomes_safety), draft.unsafe, "outcomes.safety", idle) {
        edit(draft.copy(unsafe = it))
    }
    Text(stringResource(R.string.outcomes_safety_explained), Modifier.testTag("outcomes.safetyExplained"))
    if (draft.unsafe) Help()
    Button(onClick = { actions.send(connectionId) }, enabled = idle, modifier = Modifier.testTag("outcomes.send")) {
        Text(stringResource(R.string.outcomes_send))
    }
}
