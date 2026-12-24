package org.example.patchwork.shell.posting

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.attachments.PostFiles
import org.example.patchwork.shell.discovery.bundledGeography
import org.example.patchwork.shell.member.LocalMemberLinks
import org.example.patchwork.shell.member.MemberScreen

val myPostsScreen = MemberScreen("myPosts", R.string.posts_title) { member ->
    val app = LocalContext.current.applicationContext
    val model: MyPostsViewModel = viewModel {
        MyPostsViewModel(PostsApi(member.api, member.did), { bundledGeography(app.assets) })
    }
    // Turning the phone must not throw away an edit.
    LaunchedEffect(Unit) { if (model.state.edit == null) model.reload() }
    BackHandler(enabled = model.state.open != null) {
        if (model.state.edit != null) model.cancelEdit() else model.open(null)
    }
    MyPostsPanel(model.state, model, LocalMemberLinks.current.openPost)
    // Outside the panel, so that reading the post again does not close a file that is open.
    model.state.open?.takeIf { model.state.edit == null }?.let { PostFiles(member, it.row.uri, it.canAddFiles) }
}

private val statusLabels = mapOf(
    "open" to R.string.status_open, "triaged" to R.string.posts_status_triaged, "assigned" to R.string.posts_status_assigned,
    "in_progress" to R.string.status_in_progress, "in-progress" to R.string.status_in_progress,
    "resolved" to R.string.status_resolved, "closed" to R.string.status_closed, "archived" to R.string.status_closed)

private val publicationLabels = mapOf(
    "projected" to R.string.posts_projected, "indexing" to R.string.posts_indexing, "sync_pending" to R.string.posts_sync_pending,
    "failed" to R.string.posts_sync_failed, "conflict" to R.string.posts_sync_conflict)

@Composable
fun MyPostsPanel(state: MyPostsState, actions: MyPostsActions, review: (uri: String) -> Unit = {}) {
    val idle = !state.busy
    state.notice?.let { Notice(it, "posts.notice") }
    if (state.busy) Text(stringResource(R.string.posts_loading), Modifier.testTag("posts.loading"))
    state.loadFailure?.let { Text(stringResource(it), Modifier.testTag("posts.error")) }
    val open = state.open
    val edit = state.edit
    if (open != null && edit != null) {
        EditPost(open, edit, idle, actions)
        return
    }
    if (open != null) TextButton(onClick = { actions.open(null) }, enabled = idle, modifier = Modifier.testTag("posts.back")) {
        Text(stringResource(R.string.posts_back))
    }
    OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("posts.refresh")) {
        Text(stringResource(R.string.posts_refresh))
    }
    if (open != null) PostDetail(open, state.notice, idle, actions, review) else state.list?.let { PostList(it, idle, actions) }
}

@Composable
private fun PostStatus(row: PostRow) {
    Text(stringResource(if (row.offer) R.string.posts_offer else R.string.posts_request))
    Text(stringResource(statusLabels[row.status] ?: R.string.status_unknown))
    Text(stringResource(publicationLabels[row.publicationState] ?: R.string.posts_publication_unknown),
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PostList(list: PostPage, idle: Boolean, actions: MyPostsActions) {
    if (list.rows.isEmpty()) Text(stringResource(R.string.posts_empty), Modifier.testTag("posts.empty"))
    list.rows.forEach { row ->
        OutlinedCard(onClick = { actions.open(row) }, enabled = idle, modifier = Modifier.fillMaxWidth().testTag("posts.row")) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.title, style = MaterialTheme.typography.titleMedium)
                PostStatus(row)
            }
        }
    }
    if (list.page > 1) TextButton(onClick = { actions.page(list.page - 1) }, enabled = idle,
        modifier = Modifier.testTag("posts.previous")) { Text(stringResource(R.string.posts_previous)) }
    if (list.hasNext) TextButton(onClick = { actions.page(list.page + 1) }, enabled = idle,
        modifier = Modifier.testTag("posts.next")) { Text(stringResource(R.string.posts_next)) }
}

@Composable
private fun PostDetail(open: OpenPost, notice: Int?, idle: Boolean, actions: MyPostsActions, review: (String) -> Unit) {
    var confirming by remember(open.row.uri) { mutableStateOf(false) }
    Text(open.post?.title ?: open.row.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
    PostStatus(open.row)
    Button(onClick = { review(open.row.uri) }, enabled = idle, modifier = Modifier.testTag("posts.review")) {
        Text(stringResource(if (open.row.offer) R.string.offers_review_asks else R.string.offers_review))
    }
    val post = open.post ?: return
    Text(post.description)
    Text(stringResource(R.string.posts_area, post.area))
    val lifecycle = open.lifecycle ?: return

    if (lifecycle.needsSync(post)) {
        if (notice != R.string.posts_public_pending) Text(stringResource(R.string.posts_public_pending), Modifier.testTag("posts.syncNeeded"))
        Button(onClick = actions::sync, enabled = idle, modifier = Modifier.testTag("posts.sync")) {
            Text(stringResource(R.string.posts_sync))
        }
    }
    if (!post.closed) {
        if (post.draft != null) Button(onClick = actions::startEdit, enabled = idle, modifier = Modifier.testTag("posts.edit")) {
            Text(stringResource(R.string.posts_edit))
        } else Text(stringResource(R.string.posts_edit_unknown), Modifier.testTag("posts.editUnknown"))
    }
    if (lifecycle.canClose(post)) {
        Text(stringResource(R.string.posts_close_help), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = actions::close, enabled = idle, modifier = Modifier.testTag("posts.close")) {
            Text(stringResource(R.string.posts_close))
        }
    }
    OutlinedButton(onClick = { confirming = true }, enabled = idle, modifier = Modifier.testTag("posts.delete")) {
        Text(stringResource(R.string.posts_delete))
    }
    if (confirming) AlertDialog(onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.posts_delete_question)) },
        text = { Text(stringResource(R.string.posts_delete_explained)) },
        confirmButton = {
            TextButton(onClick = { confirming = false; actions.delete() }, modifier = Modifier.testTag("posts.delete.confirm")) {
                Text(stringResource(R.string.posts_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = { confirming = false }, modifier = Modifier.testTag("posts.delete.cancel")) {
                Text(stringResource(R.string.posts_delete_cancel))
            }
        })
}

@Composable
private fun EditPost(open: OpenPost, edit: PostEdit, idle: Boolean, actions: MyPostsActions) {
    Text(stringResource(R.string.posts_edit_about))
    if (open.post?.countyId != null) Text(stringResource(R.string.posts_edit_county, open.post.area), Modifier.testTag("posts.county"))
    PostFields(edit.draft, edit.area, edit.refusal, idle, actions::edit)
    if (edit.issues.isNotEmpty()) Issues(edit.issues)
    RefusalText(edit.refusal, RefusalPlace.ACTION)
    Button(onClick = actions::saveEdit, enabled = idle, modifier = Modifier.testTag("posts.save")) {
        Text(stringResource(R.string.posts_save))
    }
    OutlinedButton(onClick = actions::cancelEdit, enabled = idle, modifier = Modifier.testTag("posts.cancelEdit")) {
        Text(stringResource(R.string.posts_cancel_edit))
    }
}
