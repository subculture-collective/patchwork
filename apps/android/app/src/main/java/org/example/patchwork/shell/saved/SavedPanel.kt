package org.example.patchwork.shell.saved

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.DiscoveryKind
import org.example.patchwork.shell.discovery.DiscoveryViewModel
import org.example.patchwork.shell.discovery.NativeDiscoveryPanel
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.discovery.categoryLabels
import org.example.patchwork.shell.discovery.kindLabels
import org.example.patchwork.shell.discovery.programLabels
import org.example.patchwork.shell.discovery.serviceLabels
import org.example.patchwork.shell.listing.ListingScreen
import org.example.patchwork.shell.listing.ListingTarget
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.CheckRow

@Composable
fun SavedScreen(member: Member) {
    val application = LocalContext.current.applicationContext as Application
    val model: SavedViewModel = viewModel {
        val geography by lazy { bundledGeography(application.assets) }
        SavedViewModel(SavedApi(member.api), { geography })
    }
    // Items can have been saved or removed here or on the web since the screen was last open.
    LaunchedEffect(Unit) { model.reload() }
    val open = model.state.open
    if (open == null) {
        SavedPanel(model.state, model)
        return
    }
    BackHandler { model.close() }
    TextButton(onClick = model::close, modifier = Modifier.testTag("saved.back")) { Text(stringResource(R.string.saved_back)) }
    val ask = LocalMemberLinks.current.ask
    val search = open.search
    if (search == null) {
        WithAppViewModels { ListingScreen(ListingTarget(open.resourceUri, "all"), ask) }
        return
    }
    if (search.incomplete) Text(stringResource(R.string.saved_incomplete), Modifier.testTag("saved.incomplete"))
    if (search.rounded) Text(stringResource(R.string.saved_distance_rounded), Modifier.testTag("saved.rounded"))
    // The search itself belongs to the member, so signing out clears it.
    val results = viewModel(key = "saved.search.${model.state.opens}") { DiscoveryViewModel(application, search.query) }
    WithAppViewModels { NativeDiscoveryPanel(ask, results) }
}

/**
 * Listings look up app-wide view models, such as the signed-in session, as they do on the Browse tab.
 * In a member screen they would otherwise make a second session of their own in the member's store.
 */
@Composable
private fun WithAppViewModels(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalViewModelStoreOwner provides LocalContext.current as ComponentActivity, content = content)
}

@Composable
fun SavedPanel(state: SavedState, actions: SavedActions) {
    Text(stringResource(R.string.saved_privacy))
    Text(stringResource(R.string.saved_alert_help))
    Text(stringResource(R.string.saved_alert_where))
    state.notice?.let { Text(stringResource(it), Modifier.testTag("saved.notice")) }
    if (state.busy) Text(stringResource(R.string.saved_loading), Modifier.testTag("saved.loading"))
    state.loadFailure?.let {
        Text(stringResource(it), Modifier.testTag("saved.error"))
        Button(onClick = actions::reload, enabled = !state.busy, modifier = Modifier.testTag("saved.retry")) {
            Text(stringResource(R.string.saved_retry))
        }
    }
    val items = state.items ?: return
    if (items.isEmpty()) {
        Text(stringResource(R.string.saved_empty), Modifier.testTag("saved.empty"))
        return
    }
    val idle = !state.busy
    Section(R.string.saved_resources, R.string.saved_no_resources, items.filter { it.isResource }, idle, actions)
    Section(R.string.saved_searches, R.string.saved_no_searches, items.filter { it.isSearch }, idle, actions)
    items.filter { !it.isResource && !it.isSearch }.forEach { Row(it, idle, actions) }
}

@Composable
private fun Section(title: Int, empty: Int, items: List<SavedItem>, idle: Boolean, actions: SavedActions) {
    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    if (items.isEmpty()) Text(stringResource(empty))
    items.forEach { Row(it, idle, actions) }
}

@Composable
private fun Row(item: SavedItem, idle: Boolean, actions: SavedActions) {
    val label = label(item)
    OutlinedCard(Modifier.fillMaxWidth().testTag("saved.item.${item.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            if (item.canOpen) {
                val open = stringResource(R.string.saved_open_named, label)
                Button(onClick = { actions.open(item.id) }, enabled = idle,
                    modifier = Modifier.testTag("saved.open.${item.id}").semantics { contentDescription = open }) {
                    Text(stringResource(R.string.saved_open))
                }
            } else if (item.isSearch) Text(stringResource(R.string.saved_cannot_open))
            if (item.isResource || item.isSearch) CheckRow(stringResource(R.string.saved_alerts), item.alerts,
                "saved.alerts.${item.id}", idle) { actions.setAlerts(item.id, it) }
            val remove = stringResource(R.string.saved_remove_named, label)
            TextButton(onClick = { actions.remove(item.id) }, enabled = idle,
                modifier = Modifier.testTag("saved.remove.${item.id}").semantics { contentDescription = remove }) {
                Text(stringResource(R.string.saved_remove))
            }
        }
    }
}

/** A resource by its name; a search by what it looks for, as the web list does. */
@Composable
private fun label(item: SavedItem): String {
    if (item.isResource) return item.name.ifEmpty { stringResource(R.string.saved_unavailable) }
    if (!item.isSearch) return stringResource(R.string.saved_unknown)
    val query = item.search?.query ?: return stringResource(R.string.saved_search)
    val parts = mutableListOf(stringResource(R.string.saved_search))
    if (query.kind != DiscoveryKind.RESOURCES) parts += stringResource(kindLabels.getValue(query.kind))
    parts += listOf(query.search, query.postalCode, query.countyId)
    if (query.savedCenter != null) parts += stringResource(R.string.saved_approximate_area)
    // These three only ever hold values the app knows.
    if (query.program.isNotEmpty()) parts += stringResource(programLabels.getValue(query.program))
    if (query.service.isNotEmpty()) parts += stringResource(serviceLabels.getValue(query.service))
    if (query.category.isNotEmpty()) parts += stringResource(categoryLabels.getValue(query.category))
    return parts.filter { it.isNotEmpty() }.joinToString(" · ")
}
