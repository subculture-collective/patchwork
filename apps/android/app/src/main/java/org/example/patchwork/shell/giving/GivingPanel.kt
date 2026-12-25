package org.example.patchwork.shell.giving

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.openWebsite
import org.example.patchwork.shell.listing.ListingAction
import org.example.patchwork.shell.member.MemberScreen
import org.example.patchwork.shell.ui.displayDate
import org.example.patchwork.shell.ui.displayLocale

/**
 * The app's one way to give: the website's page, in the phone's own browser. It names no amount and promises
 * nothing in return. [off] is the server saying that it takes no gifts now.
 */
@Composable
fun SupportEntry(off: Boolean, act: (ListingAction) -> Boolean) {
    var unopened by remember { mutableStateOf<String?>(null) }
    Heading(stringResource(R.string.giving_entry_title))
    Text(stringResource(R.string.giving_entry_use))
    Text(stringResource(R.string.giving_entry_boundary))
    Text(stringResource(R.string.giving_entry_charity))
    if (off) {
        Text(stringResource(R.string.giving_unavailable), Modifier.testTag("home.give.off"))
        return
    }
    OutlinedButton(onClick = {
        val page = BuildConfig.WEB_ORIGIN.trimEnd('/') + GIVE_PATH
        unopened = page.takeUnless { act(ListingAction.Open(page)) }
    }, modifier = Modifier.testTag("home.give")) { Text(stringResource(R.string.giving_entry_action)) }
    unopened?.let { Text(stringResource(R.string.listing_unopened, it), Modifier.testTag("home.give.unopened")) }
}

val giftsScreen = MemberScreen("gifts", R.string.giving_gifts_title) { member ->
    val context = LocalContext.current
    val model: GiftsViewModel = viewModel { GiftsViewModel(GivingApi(member.api)) }
    // Gifts are made and managed on the website, so they are read again when the person comes back.
    LifecycleResumeEffect(model) {
        model.load()
        onPauseOrDispose {}
    }
    GiftsPanel(model.state, model::load, BuildConfig.WEB_ORIGIN.trimEnd('/') + MANAGE_PATH) {
        openWebsite(context, BuildConfig.WEB_ORIGIN, MANAGE_PATH)
    }
}

/** [manage] opens [managePage] in the browser, and is false when the phone cannot. */
@Composable
fun GiftsPanel(state: GiftsState, reload: () -> Unit, managePage: String, manage: () -> Boolean) {
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (state.busy) Text(stringResource(R.string.giving_loading), announced.testTag("gifts.loading"))
    state.failure?.let {
        Text(stringResource(it), announced.testTag("gifts.error"))
        OutlinedButton(onClick = reload, enabled = !state.busy, modifier = Modifier.testTag("gifts.retry")) {
            Text(stringResource(R.string.listing_retry))
        }
    }
    val history = state.history ?: return
    if (history.gifts.isEmpty() && history.monthly.isEmpty()) {
        Text(stringResource(R.string.giving_empty), Modifier.testTag("gifts.empty"))
    }
    if (history.monthly.isNotEmpty()) Heading(stringResource(R.string.giving_monthly))
    history.monthly.forEach { gift ->
        val period = periodText(gift)?.let { stringResource(it, displayDate(gift.periodEnd.orEmpty())) }
        Entry("gifts.monthly", listOfNotNull(stringResource(R.string.giving_per_month, dollars(gift.amountMinor)),
            gift.recipient, stringResource(monthlyStatusText(gift.status)), period))
    }
    if (history.gifts.isNotEmpty()) Heading(stringResource(R.string.giving_past))
    history.gifts.forEach { gift ->
        Entry("gifts.gift", listOf(dollars(gift.amountMinor), gift.recipient, displayDate(gift.createdAt),
            stringResource(giftStatusText(gift.status))))
    }
    if (!history.manageable) return
    var unopened by remember { mutableStateOf(false) }
    Text(stringResource(R.string.giving_manage_help))
    OutlinedButton(onClick = { unopened = !manage() }, modifier = Modifier.testTag("gifts.manage")) {
        Text(stringResource(R.string.giving_manage))
    }
    if (unopened) Text(stringResource(R.string.listing_unopened, managePage), Modifier.testTag("gifts.unopened"))
}

/** One gift, read by a screen reader as one item. */
@Composable
private fun Entry(tag: String, lines: List<String>) {
    OutlinedCard(Modifier.fillMaxWidth().testTag(tag).semantics(mergeDescendants = true) {}) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEachIndexed { index, line ->
                Text(line, style = if (index == 0) MaterialTheme.typography.titleMedium
                    else MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun dollars(cents: Long): String = NumberFormat.getCurrencyInstance(displayLocale())
    .apply { currency = Currency.getInstance("USD") }.format(BigDecimal.valueOf(cents, 2))
