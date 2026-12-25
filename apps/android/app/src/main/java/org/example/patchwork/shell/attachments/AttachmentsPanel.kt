package org.example.patchwork.shell.attachments

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.Member
import org.example.patchwork.shell.ui.SecureWindow
import org.example.patchwork.shell.ui.activity

private const val MAX_ZOOM = 4

/** The private files of the member's own post, with the phone's own pickers. Neither needs a permission. */
@Composable
fun PostFiles(member: Member, postUri: String, canAdd: Boolean) {
    val app = LocalContext.current.applicationContext
    val model: AttachmentsViewModel = viewModel(key = "attachments $postUri") {
        AttachmentsViewModel(AttachmentsApi(member.api), postUri, { openFile(app, it) })
    }
    val pickers = rememberPickers(model)
    AttachmentsPanel(model.state, model, canAdd, pickers.image, pickers.pdf)
}

/** Opens the phone's own apps for choosing a file or taking a photo. */
class Pickers(val image: () -> Unit, val pdf: () -> Unit, val camera: () -> Unit)

/** Loads the files of [model], and closes an open one when the person goes back or leaves the screen. */
@Composable
fun rememberPickers(model: AttachmentsViewModel): Pickers {
    val context = LocalContext.current
    val app = context.applicationContext
    LaunchedEffect(model) { model.reload() }
    DisposableEffect(model) {
        // Turning the phone keeps a file open. Leaving the screen does not.
        onDispose { if (context.activity()?.isChangingConfigurations != true) model.closeFile() }
    }
    BackHandler(enabled = model.state.shown != null) { model.closeFile() }
    val chosen = { uri: Uri? -> model.chosen(uri?.let { { readPicked(app.contentResolver, it) } }) }
    val image = rememberLauncherForActivityResult(PickVisualMedia(), chosen)
    val pdf = rememberLauncherForActivityResult(OpenDocument(), chosen)
    val choose = { launch: () -> Unit ->
        model.choosing()
        try { launch() } catch (_: ActivityNotFoundException) { model.cannotChoose() }
    }
    val camera = rememberLauncherForActivityResult(TakePhoto()) { taken ->
        // The camera app's access ends here, not when that app does.
        app.revokeUriPermission(photoFolder(app), TakePhoto.ACCESS)
        model.photographed(taken)
    }
    return Pickers(
        image = { choose { image.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) } },
        pdf = { choose { pdf.launch(arrayOf(PDF)) } },
        camera = {
            model.photographing()?.let { name ->
                try { camera.launch(photoFolder(app).buildUpon().appendPath(name).build()) } catch (_: ActivityNotFoundException) {
                    model.cannotChoose(R.string.attachments_no_camera)
                }
            }
        })
}

/** What the files are for, in words. */
class FilesText(@StringRes val title: Int, @StringRes val help: Int, @StringRes val removal: Int, @StringRes val empty: Int,
    @StringRes val deletion: Int)

private val postText = FilesText(R.string.attachments_title, R.string.attachments_help, R.string.attachments_removed_with_post,
    R.string.attachments_empty, R.string.attachments_delete_explained)

@Composable
fun AttachmentsPanel(state: AttachmentsState, actions: AttachmentsActions, canAdd: Boolean, pickImage: () -> Unit, pickPdf: () -> Unit,
    takePhoto: (() -> Unit)? = null, text: FilesText = postText) {
    val idle = !state.busy
    Text(stringResource(text.title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(text.help), style = MaterialTheme.typography.bodySmall)
    if (canAdd) Text(stringResource(R.string.attachments_privacy), Modifier.testTag("attachments.privacy"),
        style = MaterialTheme.typography.bodySmall)
    Text(stringResource(text.removal), style = MaterialTheme.typography.bodySmall)
    state.notice?.let { Announced(it, "attachments.notice") }
    state.shown?.let {
        OpenedFile(it, idle, actions)
        return
    }
    if (state.busy && state.upload?.step != UploadStep.SENDING) Announced(R.string.attachments_loading, "attachments.loading")
    state.loadFailure?.let { Announced(it, "attachments.error") }
    OutlinedButton(onClick = actions::reload, enabled = idle, modifier = Modifier.testTag("attachments.refresh")) {
        Text(stringResource(R.string.attachments_refresh))
    }
    state.list?.let { FileList(it, text, idle, actions) }

    state.upload?.let { PendingUpload(it, idle, actions) }
    if (state.checking) Announced(R.string.attachments_checking, "attachments.checking")
    // Until the list has loaded, nobody can say whether there is room for another file.
    if (canAdd && state.list != null && state.upload == null && !state.checking) {
        if (state.full) Text(stringResource(R.string.attachments_full), Modifier.testTag("attachments.full")) else {
            takePhoto?.let {
                OutlinedButton(onClick = it, enabled = idle, modifier = Modifier.testTag("attachments.takePhoto")) {
                    Text(stringResource(R.string.attachments_take_photo))
                }
            }
            OutlinedButton(onClick = pickImage, enabled = idle, modifier = Modifier.testTag("attachments.pickImage")) {
                Text(stringResource(R.string.attachments_choose_image))
            }
            OutlinedButton(onClick = pickPdf, enabled = idle, modifier = Modifier.testTag("attachments.pickPdf")) {
                Text(stringResource(R.string.attachments_choose_pdf))
            }
        }
    }
}

@Composable
internal fun Announced(text: Int, tag: String) {
    Text(stringResource(text), Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun FileName(name: String, size: Long) {
    Text(name, style = MaterialTheme.typography.titleSmall)
    Text(Formatter.formatShortFileSize(LocalContext.current, size), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PendingUpload(upload: Upload, idle: Boolean, actions: AttachmentsActions) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("attachments.upload")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FileName(upload.file.name, upload.file.size)
            upload.problem?.let { Announced(it, "attachments.problem") }
            when (upload.step) {
                UploadStep.CHOSEN -> Text(stringResource(R.string.attachments_not_sent), Modifier.testTag("attachments.notSent"))
                UploadStep.SENDING -> Announced(R.string.attachments_sending, "attachments.sending")
                UploadStep.UNCONFIRMED -> Announced(R.string.attachments_unconfirmed, "attachments.unconfirmed")
                UploadStep.REJECTED -> Unit
            }
            if (upload.step == UploadStep.CHOSEN || upload.step == UploadStep.UNCONFIRMED) {
                Button(onClick = actions::upload, enabled = idle, modifier = Modifier.testTag("attachments.send")) {
                    Text(stringResource(if (upload.step == UploadStep.CHOSEN) R.string.attachments_send else R.string.attachments_send_again))
                }
            }
            if (upload.step != UploadStep.SENDING) {
                OutlinedButton(onClick = actions::dropUpload, enabled = idle, modifier = Modifier.testTag("attachments.drop")) {
                    Text(stringResource(R.string.attachments_drop))
                }
            }
        }
    }
}

@Composable
private fun FileList(files: List<Attachment>, text: FilesText, idle: Boolean, actions: AttachmentsActions) {
    var deleting by remember { mutableStateOf<Attachment?>(null) }
    if (files.isEmpty()) Text(stringResource(text.empty), Modifier.testTag("attachments.empty"))
    files.forEach { file ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FileName(file.name, file.size)
                Text(stringResource(file.status.label), Modifier.testTag("attachments.status.${file.id}"))
                if (file.status == FileStatus.READY) {
                    Button(onClick = { actions.open(file) }, enabled = idle, modifier = Modifier.testTag("attachments.open.${file.id}")) {
                        Text(stringResource(R.string.attachments_open, file.name))
                    }
                }
                if (file.status != FileStatus.REMOVING) {
                    OutlinedButton(onClick = { deleting = file }, enabled = idle, modifier = Modifier.testTag("attachments.delete.${file.id}")) {
                        Text(stringResource(R.string.attachments_delete, file.name))
                    }
                }
            }
        }
    }
    deleting?.let { file ->
        AlertDialog(onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.attachments_delete_question)) },
            text = { Column { Text(file.name); Text(stringResource(text.deletion)) } },
            confirmButton = {
                TextButton(onClick = { deleting = null; actions.delete(file) }, modifier = Modifier.testTag("attachments.delete.confirm")) {
                    Text(stringResource(R.string.attachments_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }, modifier = Modifier.testTag("attachments.delete.cancel")) {
                    Text(stringResource(R.string.attachments_delete_cancel))
                }
            })
    }
}

/** The file itself, drawn by the app. No screenshot or recent-apps preview of it is kept. */
@Composable
internal fun OpenedFile(shown: ShownFile, idle: Boolean, actions: AttachmentsActions) {
    SecureWindow()
    var zoom by remember(shown.file) { mutableIntStateOf(1) }
    val label = stringResource(R.string.attachments_page, shown.name, shown.page + 1, shown.file.pages)
    Button(onClick = actions::closeFile, modifier = Modifier.testTag("attachments.close")) { Text(stringResource(R.string.attachments_close)) }
    Text(label, Modifier.testTag("attachments.page").semantics { liveRegion = LiveRegionMode.Polite })
    if (shown.page > 0) OutlinedButton(onClick = { actions.page(shown.page - 1) }, enabled = idle, modifier = Modifier.testTag("attachments.previous")) {
        Text(stringResource(R.string.attachments_previous))
    }
    if (shown.page + 1 < shown.file.pages) OutlinedButton(onClick = { actions.page(shown.page + 1) }, enabled = idle,
        modifier = Modifier.testTag("attachments.next")) { Text(stringResource(R.string.attachments_next)) }
    OutlinedButton(onClick = { zoom++ }, enabled = zoom < MAX_ZOOM, modifier = Modifier.testTag("attachments.larger")) {
        Text(stringResource(R.string.attachments_larger))
    }
    OutlinedButton(onClick = { zoom-- }, enabled = zoom > 1, modifier = Modifier.testTag("attachments.smaller")) {
        Text(stringResource(R.string.attachments_smaller))
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth * zoom
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Image(shown.image, contentDescription = label, contentScale = ContentScale.FillBounds, modifier = Modifier.width(width)
                .aspectRatio(shown.image.width / shown.image.height.toFloat()).testTag("attachments.image"))
        }
    }
}
