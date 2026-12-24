package org.example.patchwork.shell.posting

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.example.patchwork.shell.discovery.PostalArea
import org.example.patchwork.shell.discovery.PublicGeography

data class PostingState(
    val draft: PostingDraft = PostingDraft(), val loading: Boolean = false, val restored: Boolean = false,
    val area: PostalArea? = null, val saveFailed: Boolean = false,
    /** Null until the person asks what is missing, and again after the next change. */
    val issues: List<PostingIssue>? = null
)

// One thread that outlives any screen, so writes keep their order and finish after the screen is gone.
@OptIn(ExperimentalCoroutinesApi::class)
private val draftWriter = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

class PostingViewModel(
    private val did: String,
    private val drafts: PostDraftStore,
    geography: () -> PublicGeography,
    private val writer: CoroutineScope = draftWriter,
    scope: CoroutineScope? = null,
    private val pause: suspend () -> Unit = { delay(800) }
) : ViewModel() {
    private val main = scope ?: viewModelScope
    private val geography = lazy(geography)
    private var pending: Job? = null
    private var unsaved = false
    var state by mutableStateOf(PostingState(loading = true))
        private set

    init {
        main.launch {
            val (saved, area) = writer.async {
                val draft = drafts.load(did)
                draft to this@PostingViewModel.geography.value.postalArea(draft?.postalCode.orEmpty())
            }.await()
            state = PostingState(saved ?: PostingDraft(), restored = saved != null, area = area)
        }
    }

    fun edit(draft: PostingDraft) {
        if (state.loading || draft == state.draft) return
        state = state.copy(draft = draft, area = geography.value.postalArea(draft.postalCode), issues = null)
        unsaved = true
        pending?.cancel()
        pending = main.launch { pause(); save() }
    }

    /** Saves at once what has not been saved, for example when the app goes to the background. */
    fun save() {
        if (!unsaved) return
        unsaved = false
        val draft = state.draft
        val written = writer.async { drafts.save(did, draft) }
        main.launch {
            val failed = !written.await()
            if (failed) unsaved = true
            state = state.copy(saveFailed = failed)
        }
    }

    fun delete() {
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
