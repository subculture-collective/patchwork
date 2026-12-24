package org.example.patchwork.shell.attachments

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure

/** [UNCONFIRMED]: the server may have the file. [REJECTED]: it looked at the file and does not take it. */
enum class UploadStep { CHOSEN, SENDING, UNCONFIRMED, REJECTED }

class Upload(val file: PickedFile, val step: UploadStep = UploadStep.CHOSEN, @StringRes val problem: Int? = null)

/** The page of a private file that is on screen. */
class ShownFile(val name: String, val file: OpenFile, val page: Int, val image: ImageBitmap)

/** Everything here is in memory only. */
data class AttachmentsState(val list: List<Attachment>? = null, val checking: Boolean = false, val upload: Upload? = null,
    val shown: ShownFile? = null, val busy: Boolean = false, @StringRes val loadFailure: Int? = null, @StringRes val notice: Int? = null,
    val limit: Int? = MAX_FILES_PER_POST) {
    /** Without a [limit] here, only the server's limit for the whole account counts. */
    val full get() = limit != null && list.orEmpty().count { it.status.uploaded } >= limit
}

interface AttachmentsActions {
    fun reload()
    fun upload()
    fun dropUpload()
    fun open(file: Attachment)
    fun page(index: Int)
    fun closeFile()
    fun delete(file: Attachment)
}

/**
 * The member's private files for one [purpose] and [subject], such as their own post. Cleared, with any
 * request still running, on sign-out. [photos] is where the camera leaves a photo, for screens that offer it.
 * A reviewer opens files of others, which are never [listed] here.
 */
class AttachmentsViewModel(
    private val api: AttachmentsApi,
    private val subject: String?,
    private val view: (ByteArray) -> OpenFile,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val purpose: String = AID_POST,
    private val limit: Int? = MAX_FILES_PER_POST,
    private val photos: PhotoInbox? = null,
    private val listed: Boolean = true
) : ViewModel(scope), AttachmentsActions {
    var state by mutableStateOf(AttachmentsState(limit = limit))
        private set
    private var grant: UploadGrant? = null
    private var choosing = false
    private var opening: Job? = null

    override fun reload() { work { refresh() } }

    /** Call just before the system picker opens. */
    fun choosing() { choosing = true }

    /**
     * Takes what the picker returned. An answer nobody here asked for is dropped: Android can deliver one
     * after a restart, when someone else may be signed in.
     */
    fun chosen(read: (() -> PickedFile)?) {
        if (!choosing) return
        choosing = false
        if (read == null || state.upload != null) return
        state = state.copy(checking = true, notice = null)
        viewModelScope.launch {
            state = try {
                val file = call(read)
                state.copy(checking = false, upload = Upload(file))
            } catch (refused: PickRefused) { state.copy(checking = false, notice = refused.reason) }
        }
    }

    fun cannotChoose(@StringRes notice: Int = R.string.attachments_no_picker) {
        choosing = false
        photos?.clear()
        state = state.copy(notice = notice)
    }

    /** Call just before the camera opens. Returns the name it may write its photo to. */
    fun photographing(): String? = photos?.open()?.also { choosing = true }

    /** Moves a photo from the phone's storage into memory. One nobody here is waiting for is deleted unread. */
    fun photographed(taken: Boolean) {
        val inbox = photos ?: return
        if (!taken || !choosing || state.upload != null) inbox.clear()
        chosen(if (taken) inbox::take else null)
    }

    override fun upload() {
        val file = state.upload?.takeIf { it.step != UploadStep.REJECTED }?.file ?: return
        work {
            state = state.copy(upload = Upload(file, UploadStep.SENDING))
            val left = try { send(file); null } catch (failure: MemberFailure) { settle(file, failure) }
            if (left == null) grant = null
            state = state.copy(upload = left?.takeUnless { it.problem == R.string.attachments_unreadable },
                notice = if (left == null) R.string.attachments_uploaded else left.problem.takeIf { it == R.string.attachments_unreadable })
            if (left == null) refresh()
        }
    }

    /** After an earlier try without an answer, looks first whether that one arrived. */
    private suspend fun send(file: PickedFile) {
        if (grant != null && arrived()) return
        val current = grant ?: call { api.authorize(file, purpose, subject) }.also { grant = it }
        call { api.upload(current, file) }
    }

    private suspend fun arrived(): Boolean {
        val known = call { api.list(purpose, subject) }.find { it.id == grant?.id }
        if (known == null) grant = null
        return known?.status?.uploaded == true
    }

    /** What is left to do after a failure, or null when the file turns out to have arrived. */
    private suspend fun settle(file: PickedFile, failure: MemberFailure): Upload? {
        val problem = attachmentFailureText(failure)
        if (failure.rejectsFile || failure.fileUnreadable) {
            grant = null
            return Upload(file, UploadStep.REJECTED, problem)
        }
        // Without a grant no byte of the file was sent.
        if (grant == null) return Upload(file, UploadStep.CHOSEN, problem)
        try { if (arrived()) return null } catch (_: MemberFailure) { return Upload(file, UploadStep.UNCONFIRMED, problem) }
        if (failure.code == "ATTACHMENT_UPLOAD_EXPIRED") grant = null
        // The server may still be reading an upload whose answer was lost, so its grant is kept for the next try.
        return Upload(file, if (grant == null || failure.status in 400..499) UploadStep.CHOSEN else UploadStep.UNCONFIRMED, problem)
    }

    override fun dropUpload() {
        if (state.busy) return
        state = state.copy(upload = null)
        if (grant != null) reload()
        grant = null
    }

    override fun open(file: Attachment) {
        if (file.status != FileStatus.READY) return
        opening = work {
            drop()
            val bytes = try { call { api.read(file.id) } } catch (failure: MemberFailure) {
                if (listed) refresh()
                state = state.copy(notice = attachmentFailureText(failure))
                return@work
            }
            var opened: OpenFile? = null
            try {
                val first = call { view(bytes).also { opened = it }.page(0) }
                state = state.copy(shown = ShownFile(file.name, checkNotNull(opened), 0, first))
                opened = null
            } catch (stopped: CancellationException) { throw stopped } catch (_: Exception) {
                state = state.copy(notice = R.string.attachments_cannot_show)
            } finally { opened?.let(::discard) }
        }
    }

    override fun page(index: Int) {
        val shown = state.shown?.takeIf { index in 0 until it.file.pages } ?: return
        opening = work {
            try {
                val image = call { shown.file.page(index) }
                state = state.copy(shown = ShownFile(shown.name, shown.file, index, image))
            } catch (stopped: CancellationException) { throw stopped } catch (_: Exception) {
                state = state.copy(notice = R.string.attachments_cannot_show)
            }
        }
    }

    /** Also stops a file that is still being fetched. */
    override fun closeFile() {
        opening?.cancel()
        drop()
    }

    private fun drop() {
        val shown = state.shown ?: return
        state = state.copy(shown = null)
        discard(shown.file)
    }

    // Closing waits for a page that is being drawn, so it must not hold up the screen.
    private fun discard(file: OpenFile) { CoroutineScope(io).launch { file.close() } }

    override fun delete(file: Attachment) {
        work {
            val failure = try { call { api.delete(file.id) }; null } catch (failure: MemberFailure) { failure }
            refresh()
            val left = state.list?.any { it.id == file.id }
            state = state.copy(notice = when {
                failure == null || left == false -> R.string.attachments_deleted
                failure.status in 400..499 -> attachmentFailureText(failure)
                left == null -> R.string.attachments_delete_unconfirmed
                else -> R.string.attachments_delete_failed
            })
        }
    }

    private suspend fun refresh() {
        state = try {
            val list = call { api.list(purpose, subject) }
            state.copy(list = list, loadFailure = null)
        } catch (failure: MemberFailure) {
            // What was shown may be out of date.
            state.copy(list = null, loadFailure = attachmentFailureText(failure))
        }
    }

    // Signing out interrupts the request or the reading, not only what would follow it.
    private suspend fun <T> call(block: () -> T): T = runInterruptible(io) { block() }

    private fun work(block: suspend () -> Unit): Job? {
        if (state.busy) return null
        state = state.copy(busy = true, notice = null)
        return viewModelScope.launch { try { block() } finally { state = state.copy(busy = false) } }
    }

    override fun onCleared() {
        drop()
        grant = null
        choosing = false
        photos?.clear()
        state = AttachmentsState(limit = limit)
    }
}
