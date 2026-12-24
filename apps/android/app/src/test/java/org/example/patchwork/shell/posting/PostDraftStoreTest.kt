package org.example.patchwork.shell.posting

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.example.patchwork.shell.storage.ProtectedBytes
import org.junit.Assert.*
import org.junit.Test

/** Stands in for the encrypted file, which needs a phone. */
class MemoryBytes : ProtectedBytes {
    var content: ByteArray? = null
    var writes = 0
    var failing = false
    var beforeWrite: () -> Unit = {}
    override fun read(): ByteArray? { check(!failing); return content }
    override fun write(content: ByteArray) {
        beforeWrite()
        check(!failing)
        writes++
        this.content = content
    }
    override fun delete() { content = null }
}

class PostDraftStoreTest {
    private val file = MemoryBytes()
    private var now = Instant.parse("2026-11-16T12:00:00Z")
    private fun store(did: String = ONE) = PostDraftStore(file) { now }.apply { keepOnly(did) }

    @Test fun oneAccountNeverGetsAnothersDraft() {
        val store = store()
        assertTrue(store.save(ONE, fictionalDraft))
        assertEquals(fictionalDraft, store().load(ONE))
        assertNull(store.load(TWO))
        val attempt = PublishAttempt("fictional-key", "2026-11-16T12:00:00Z", "0".repeat(64))
        assertTrue(store.save(ONE, fictionalDraft, attempt))
        assertEquals(attempt, store().attempt(ONE))
        assertNull(store.attempt(TWO))
        assertFalse(store.save(TWO, PostingDraft(title = "Fictional other")))
        store.delete(TWO)
        assertEquals(fictionalDraft, store.load(ONE))
        store.keepOnly(TWO)
        assertNull(file.content)
        assertNull(store.load(TWO))
    }

    @Test fun nothingIsReadOrWrittenBeforeSomeoneSignsIn() {
        store().save(ONE, fictionalDraft)
        val restarted = PostDraftStore(file) { now }
        assertNull(restarted.load(ONE))
        assertFalse(restarted.save(ONE, PostingDraft(title = "Fictional late")))
        restarted.removeExpired()
        assertNotNull(file.content)
    }

    @Test fun lastsSevenDaysFromTheLastChange() {
        val store = store()
        store.save(ONE, fictionalDraft)
        now = now.plus(Duration.ofDays(6))
        store.save(ONE, fictionalDraft.copy(title = "Fictional change"))
        now = now.plus(Duration.ofDays(7)).minusMillis(1)
        assertEquals("Fictional change", store.load(ONE)?.title)
        now = now.plusMillis(1)
        assertNull(store.load(ONE))
        assertNull(file.content)
    }

    @Test fun removesExpiredFutureAndUnreadableDraftsWithoutASignIn() {
        store().save(ONE, fictionalDraft)
        now = now.plus(Duration.ofDays(7))
        PostDraftStore(file) { now }.removeExpired()
        assertNull(file.content)
        store().save(ONE, fictionalDraft)
        now = now.minusMillis(1)
        assertNull(store().load(ONE))
        assertNull(file.content)
        store().save(ONE, fictionalDraft, PublishAttempt("not a key!", "2026-11-16T12:00:00Z", "0".repeat(64)))
        assertNull(store().load(ONE))
        listOf("not json", "{}", """{"owner":"$ONE","savedAt":0,"draft":{}}""").forEach {
            file.content = it.toByteArray()
            assertNull(store().load(ONE))
            assertNull(file.content)
        }
        store().save(ONE, fictionalDraft)
        file.failing = true
        assertNull(store().load(ONE))
        assertNull(file.content)
    }

    @Test fun reportsAFailedSaveAndAnUntouchedFormKeepsNothing() {
        val store = store()
        file.failing = true
        assertFalse(store.save(ONE, fictionalDraft))
        file.failing = false
        assertTrue(store.save(ONE, fictionalDraft))
        assertTrue(store.save(ONE, PostingDraft()))
        assertNull(file.content)
    }

    @Test fun signingOutWaitsForARunningSaveAndThenDeletes() {
        val store = store()
        val writing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        file.beforeWrite = { writing.countDown(); finish.await(5, TimeUnit.SECONDS) }
        val save = thread { store.save(ONE, fictionalDraft) }
        assertTrue(writing.await(5, TimeUnit.SECONDS))
        val signOut = thread { store.forget() }
        signOut.join(100)
        assertTrue(signOut.isAlive)
        finish.countDown()
        save.join()
        signOut.join()
        assertNull(file.content)
        assertFalse(store.save(ONE, fictionalDraft))
        assertNull(file.content)
    }

    private companion object { const val ONE = "did:plc:fictional-one"; const val TWO = "did:plc:fictional-two" }
}
