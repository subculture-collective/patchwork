package org.example.patchwork.shell.posting

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.discovery.PostalArea
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.MemberFailure

data class PostingState(
    val draft: PostingDraft = PostingDraft(), val loading: Boolean = false, val restored: Boolean = false,
    val area: PostalArea? = null, val saveFailed: Boolean = false,
    /** Null until the person asks what is missing, and again after the next change. */
    val issues: List<PostingIssue>? = null,
    val publishing: Boolean = false,
    /** Set from just before a post is sent until the server settles it. It is saved with the draft. */
    val attempt: PublishAttempt? = null,
    val refusal: PostRefusal? = null,
    /** The last post is public and its draft is gone. */
    val published: Boolean = false,
    /** That post's address, to add private files to it. */
    val publishedUri: String? = null,
    /** A post begun from a listing while another draft was here. The person chooses which to keep. */
    val offered: PostingDraft? = null
) {
    /** An earlier try had no answer, so that post may already be public. */
    val unconfirmed get() = attempt != null && !publishing
}

// One thread that outlives any screen, so writes keep their order and finish after the screen is gone.
@OptIn(ExperimentalCoroutinesApi::class)
private val draftWriter = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

class PostingViewModel(
    private val did: String,
    private val api: PostsApi,
    private val drafts: PostDraftStore,
    geography: () -> PublicGeography,
    private val writer: CoroutineScope = draftWriter,
    scope: CoroutineScope? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend () -> Unit = { delay(800) }
) : ViewModel() {
    private val main = scope ?: viewModelScope
    private val geography = lazy(geography)
    private var pending: Job? = null
    private var unsaved = false
    private var starting: PostingDraft? = null
    var state by mutableStateOf(PostingState(loading = true))
        private set

    init {
        main.launch {
            state = writer.async {
                val draft = drafts.load(did)
                PostingState(draft ?: PostingDraft(), restored = draft != null, attempt = drafts.attempt(did),
                    area = this@PostingViewModel.geography.value.postalArea(draft?.postalCode.orEmpty()))
            }.await()
            starting?.let { starting = null; start(it) }
        }
    }

    fun edit(draft: PostingDraft) {
        if (state.loading || state.publishing || draft == state.draft) return
        state = state.copy(draft = draft, area = geography.value.postalArea(draft.postalCode), issues = null,
            refusal = null, published = false)
        unsaved = true
        pending?.cancel()
        pending = main.launch { pause(); save() }
    }

    /** Saves at once what has not been saved, for example when the app goes to the background. */
    fun save() {
        if (!unsaved) return
        unsaved = false
        val (draft, attempt) = state.draft to state.attempt
        val written = writer.async { drafts.save(did, draft, attempt) }
        main.launch {
            val failed = !written.await()
            if (failed) unsaved = true
            state = state.copy(saveFailed = failed)
        }
    }

    /** Puts a post begun elsewhere in the form, or asks first when that would replace a draft. */
    fun start(draft: PostingDraft) {
        if (state.loading) { starting = draft; return }
        // A ZIP the app has no area for would only have to be deleted again.
        val usable = if (geography.value.postalArea(draft.postalCode) == null) draft.copy(postalCode = "") else draft
        if (state.draft == PostingDraft() && !state.publishing) { edit(usable); save() }
        else if (usable != state.draft) state = state.copy(offered = usable)
    }

    fun answerOffered(use: Boolean) {
        val offered = state.offered ?: return
        if (state.publishing) return
        state = state.copy(offered = null)
        if (use) { edit(offered); save() }
    }

    /**
     * Sends the draft once, because the person pressed publish. The key is on the phone before anything is
     * sent, and stays there until the server settles that post.
     */
    fun publish(zone: ZoneId = ZoneId.systemDefault()) {
        if (state.loading || state.publishing) return
        val (issues, post) = state.draft.check(state.area, zone)
        state = state.copy(issues = issues.ifEmpty { null }, refusal = null, published = false)
        if (post == null) return
        pending?.cancel()
        unsaved = false
        val draft = state.draft
        val earlier = state.attempt
        val retry = earlier?.digest == post.digest()
        val attempt = if (earlier != null && retry) earlier else PublishAttempt(UUID.randomUUID().toString(),
            Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(), post.digest())
        state = state.copy(publishing = true, attempt = attempt)
        main.launch {
            if (!writer.async { drafts.save(did, draft, attempt) }.await()) {
                unsaved = true
                state = state.copy(publishing = false, attempt = earlier, saveFailed = true,
                    refusal = PostRefusal(RefusalPlace.ACTION, R.string.posting_publish_unsaved))
                return@launch
            }
            try {
                val uri = withContext(io) { api.publish(post, attempt) }
                state = PostingState(published = true, publishedUri = uri, offered = state.offered)
                writer.launch { drafts.delete(did) }
            } catch (failure: MemberFailure) {
                val settled = failure.settlesPublishing(retry)
                val left = if (!settled) attempt else earlier.takeUnless { retry }
                state = state.copy(publishing = false, saveFailed = false, attempt = left,
                    refusal = if (failure.refused && failure.code != "REVISION_CONFLICT") postRefusal(failure) else null)
                if (settled) writer.launch { drafts.save(did, draft, left) }
            }
        }
    }

    fun delete() {
        if (state.publishing) return
        pending?.cancel()
        unsaved = false
        state = PostingState()
        writer.launch { drafts.delete(did) }
    }

    fun check(zone: ZoneId = ZoneId.systemDefault()) {
        if (!state.loading) state = state.copy(issues = state.draft.check(state.area, zone).first)
    }

    // After a sign-out the store refuses this; after a session that only ended it keeps the last words typed.
    override fun onCleared() = save()
}
