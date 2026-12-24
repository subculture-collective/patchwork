package org.example.patchwork.shell.posting

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

class PostingViewModelTest {
    private val did = "did:plc:fictional-one"
    private val file = MemoryBytes()
    private val drafts = PostDraftStore(file).apply { keepOnly(did) }
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private var pause = CompletableDeferred<Unit>()

    /** Ends the wait for the person to stop typing. */
    private fun elapse() {
        val waiting = pause
        pause = CompletableDeferred()
        waiting.complete(Unit)
    }

    private fun model(writer: CoroutineScope = scope) =
        PostingViewModel(did, drafts, ::testGeography, writer, scope) { pause.await() }

    private fun saved() = drafts.load(did)

    @Test fun savesAfterAPauseAndOffersTheDraftAgain() {
        val model = model()
        model.edit(PostingDraft(title = "Fict"))
        model.edit(PostingDraft(title = "Fictional"))
        assertEquals(0, file.writes)
        elapse()
        assertEquals(1, file.writes)
        val again = model()
        assertTrue(again.state.restored)
        assertEquals("Fictional", again.state.draft.title)
    }

    @Test fun savesAtOnceInTheBackgroundButNeverWithoutAChange() {
        drafts.save(did, fictionalDraft)
        val model = model()
        model.save()
        assertEquals(1, file.writes)
        assertNotNull(model.state.area)
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        model.save()
        assertEquals("Fictional change", saved()?.title)
        model.save()
        elapse()
        assertEquals(2, file.writes)
    }

    @Test fun saysWhenItCouldNotSaveAndTriesAgain() {
        val model = model()
        file.failing = true
        model.edit(fictionalDraft)
        elapse()
        assertTrue(model.state.saveFailed)
        assertEquals(fictionalDraft, model.state.draft)
        file.failing = false
        model.save()
        assertFalse(model.state.saveFailed)
        assertEquals(fictionalDraft, saved())
    }

    @Test fun deletingEmptiesTheFormAndStopsTheWaitingSave() {
        drafts.save(did, fictionalDraft)
        val model = model()
        model.edit(fictionalDraft.copy(title = "Fictional change"))
        model.delete()
        elapse()
        assertEquals(PostingDraft(), model.state.draft)
        assertNull(file.content)
    }

    @Test fun aSaveStillWaitingAtSignOutNeverBringsTheDraftBack() {
        val queued = HeldDispatcher()
        val held = ViewModelStore()
        val model = ViewModelProvider(held, viewModelFactory { initializer { model(CoroutineScope(queued)) } })[PostingViewModel::class.java]
        queued.run()
        model.edit(fictionalDraft)
        model.save()
        drafts.forget()
        // Clearing the member's screens is what a sign-out does next.
        held.clear()
        queued.run()
        assertNull(file.content)
    }

    @Test fun leavingBecauseTheSessionEndedKeepsTheLastWords() {
        val held = ViewModelStore()
        val model = ViewModelProvider(held, viewModelFactory { initializer { model() } })[PostingViewModel::class.java]
        model.edit(fictionalDraft)
        held.clear()
        assertEquals(fictionalDraft, saved())
    }

    @Test fun checksOnRequestAndForgetsTheAnswerAfterAChange() {
        val model = model()
        model.check(ZoneOffset.UTC)
        assertEquals(3, model.state.issues?.size)
        model.edit(fictionalDraft)
        assertNull(model.state.issues)
        model.check(ZoneOffset.UTC)
        assertEquals(emptyList<PostingIssue>(), model.state.issues)
    }
}

/** Runs nothing until asked, like a writer thread that is still busy. */
private class HeldDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
    fun run() { while (queue.isNotEmpty()) queue.removeFirst().run() }
}
