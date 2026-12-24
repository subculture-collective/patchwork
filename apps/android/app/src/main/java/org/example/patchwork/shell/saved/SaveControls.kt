package org.example.patchwork.shell.saved

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.DiscoveryState
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.posting.PostingDraft
import org.json.JSONObject

/** The signed-in member, or null when nobody may save. */
val LocalSaveMember = compositionLocalOf<Member?> { null }

/** Opens the composer from a member screen, as a listing on the Browse tab does. */
val LocalAskCommunity = compositionLocalOf<(PostingDraft) -> Unit> { {} }

data class SaveStatus(val busy: Boolean = false, val saved: Boolean = false, @StringRes val message: Int? = null)

@Composable
fun SaveListing(resourceUri: String) {
    SaveControl(R.string.saved_save_resource, resourceUri, "saved.save.resource") { resourceToSave(resourceUri) }
}

/** Saves the search behind the results on screen, and says what of it cannot be kept. */
@Composable
fun SaveSearch(state: DiscoveryState) {
    val context = LocalContext.current.applicationContext
    val query = state.query
    val position = state.position
    // Only a signed-in member saves anything, so only they need to be told what a save would keep.
    if (LocalSaveMember.current != null) {
        if (position != null) Text(stringResource(R.string.saved_position_note), Modifier.testTag("saved.note.position"))
        if (query.status.isNotEmpty() || query.dataset != "all") {
            Text(stringResource(R.string.saved_filters_left_out), Modifier.testTag("saved.note.filters"))
        }
    }
    SaveControl(R.string.saved_save_search, query.copy(page = 1) to position, "saved.save.search") {
        searchInput(searchToSave(query, position) { bundledGeography(context.assets) })
    }
}

/** [input] may read files, so it runs off the UI thread. A different [identity] starts over. */
@Composable
private fun SaveControl(@StringRes label: Int, identity: Any, tag: String, input: () -> JSONObject) {
    val member = LocalSaveMember.current
    var status by remember(member, identity) { mutableStateOf(SaveStatus()) }
    val key = remember(member, identity) { UUID.randomUUID().toString() }
    val scope = key(member, identity) { rememberCoroutineScope() }
    SaveButton(status, label, tag) {
        if (member == null) status = SaveStatus(message = R.string.saved_sign_in)
        else {
            status = SaveStatus(busy = true)
            scope.launch {
                status = try {
                    withContext(Dispatchers.IO) { SavedApi(member.api).save(input(), key) }
                    SaveStatus(saved = true, message = R.string.saved_confirmed)
                } catch (failure: MemberFailure) {
                    SaveStatus(message = savedFailureText(failure.code))
                }
            }
        }
    }
}

@Composable
fun SaveButton(status: SaveStatus, @StringRes label: Int, tag: String, save: () -> Unit) {
    OutlinedButton(onClick = save, enabled = !status.busy && !status.saved, modifier = Modifier.testTag(tag)) {
        Text(stringResource(if (status.saved) R.string.saved_saved else label))
    }
    status.message?.let {
        Text(stringResource(it), Modifier.testTag("$tag.message").semantics { liveRegion = LiveRegionMode.Polite })
    }
}
