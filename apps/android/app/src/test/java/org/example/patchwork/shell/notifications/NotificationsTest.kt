package org.example.patchwork.shell.notifications

import kotlinx.coroutines.Dispatchers
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.LinkTarget
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.fixture
import org.example.patchwork.shell.profile.wire
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class NotificationsTest {
    private val server = ProfileServer()
    private val model = NotificationsViewModel(NotificationsApi(server.api), DID, server.scope(), Dispatchers.Unconfined)
    private val list = fixture("notification-list")
    private val archived = fixture("notification-list-archived")
    private val changes = fixture("notification-changes")
    private val refusals = fixture("notification-refusals")

    private fun loaded() {
        server.answer(list); model.reload(); server.sent()
    }
    private fun list(edit: JSONObject.() -> Unit) = fixture("notification-list").apply {
        remove("nextCursor")
        getJSONArray("items").getJSONObject(0).edit()
    }
    private fun item(id: String) = model.state.items!!.single { it.id == id }

    @After fun stop() = server.stop()

    @Test fun showsTheServersListItsCountsAndTheNextPage() {
        server.answer(list); model.reload()
        assertEquals("GET /api/notifications?filter=all&limit=20", server.sent().line)
        assertEquals(listOf(CHAT, OFFER, GROUP), model.state.items!!.map { it.id })
        assertEquals(listOf(2, 4), listOf(model.state.unread, model.state.total))
        // A page can repeat what moved between the two requests.
        server.answer(list { put("id", ARCHIVED) }); model.more()
        assertEquals("GET /api/notifications?filter=all&limit=20&cursor=$GROUP", server.sent().line)
        assertEquals(listOf(CHAT, OFFER, GROUP, ARCHIVED), model.state.items!!.map { it.id })
        assertNull(model.state.next)
        for ((filter, name) in listOf(NotificationFilter.UNREAD to "unread", NotificationFilter.READ to "read",
            NotificationFilter.ARCHIVED to "archived")) {
            server.answer(archived); model.filter(filter)
            assertEquals("GET /api/notifications?filter=$name&limit=20", server.sent().line)
        }
        assertTrue(model.state.items!!.single().archived)
        assertFalse(model.state.toString().contains("Patchwork notice"))
    }

    @Test fun changesUseOneKeyUntilTheyWorkAndTheListComesFromTheServer() {
        loaded()
        server.drop(); server.answer(list); model.mark(item(CHAT), true)
        val lost = server.sent()
        assertEquals("POST /api/notifications/read", lost.line)
        assertEquals(mapOf("notificationId" to CHAT, "read" to true), wire(lost.body))
        assertEquals(R.string.member_offline, model.state.notice)
        assertFalse(item(CHAT).read)
        server.sent()
        server.answer(changes.getJSONObject("read")); server.answer(list { put("read", true) })
        model.mark(item(CHAT), true)
        assertEquals(lost.key, server.sent().key)
        assertTrue(item(CHAT).read)
        assertEquals(R.string.notifications_marked_read, model.state.notice)
        server.sent()
        server.answer(changes.getJSONObject("readAll")); server.answer(list); model.markAllRead()
        assertEquals("POST /api/notifications/read-all", server.sent().line)
        server.sent()
        server.answer(changes.getJSONObject("archived")); server.answer(list); model.archive(item(OFFER))
        val archive = server.sent()
        assertEquals("POST /api/notifications/archive", archive.line)
        assertEquals(mapOf("notificationId" to OFFER), wire(archive.body))
        assertNotEquals(lost.key, archive.key)
    }

    @Test fun somethingDeletedElsewhereIsSaidPlainly() {
        loaded()
        val gone = refusals.getJSONObject("notFound")
        server.refuse(gone.getString("code"), gone.getInt("status")); server.answer(archived)
        model.archive(item(CHAT))
        assertEquals(R.string.notifications_gone, model.state.notice)
        assertEquals(ARCHIVED, model.state.items!!.single().id)
    }

    @Test fun openingGoesToTheScreenAndMarksRead() {
        loaded()
        server.answer(changes.getJSONObject("read")); model.open(item(CHAT))
        assertEquals(LinkTarget.Chat("7d1f3c52-0000-4000-8000-000000000003"), model.target!!.targetFor(DID))
        assertNull("Another member never gets it", model.target!!.targetFor("did:plc:other"))
        assertEquals("POST /api/notifications/read", server.sent().line)
        assertEquals(1, model.state.unread)
        // The screen opens although marking fails.
        model.target = null
        server.drop(); model.open(item(OFFER))
        assertEquals(LinkTarget.Inbox(), model.target!!.target)
        assertEquals(1, model.state.unread)
    }

    @Test fun aTapUsesOnlyTheMembersOwnListForItsScreen() {
        // It can be on a later page, or in the archive.
        server.answer(list); server.answer(list { put("id", ARCHIVED).put("read", true).put("actionUrl", "/verification") }); server.answer(list)
        model.tapped(ARCHIVED, DID)
        assertEquals("GET /api/notifications?filter=all&limit=100", server.sent().line)
        assertEquals("GET /api/notifications?filter=all&limit=100&cursor=$GROUP", server.sent().line)
        assertEquals(LinkTarget.Verification, model.target!!.target)
        assertNull(model.state.notice)
        assertEquals(3, model.state.items!!.size)
    }

    @Test fun aTapThatLeadsNowhereShowsTheListAndSaysWhy() {
        server.answer(list { }); server.answer(archived); server.answer(list)
        model.tapped("7d1f3c52-0000-4000-8000-000000000999", null)
        assertEquals(R.string.notifications_gone, model.state.notice)
        assertEquals(3, model.state.items!!.size)
        assertEquals(3, server.requests)
        // For someone else: nothing is looked up.
        server.answer(list); model.tapped(CHAT, "did:plc:other")
        assertEquals(R.string.notifications_other_account, model.state.notice)
        assertEquals(4, server.requests)
        assertNull(model.target)
    }

    @Test fun aPathThisVersionDoesNotKnowIsOfferedOnTheWebsite() {
        for (path in listOf("/future/page", "/settings")) {
            server.answer(list { put("actionUrl", path).put("type", "future_type").put("read", true) }); model.reload()
            model.open(model.state.items!!.first())
            assertEquals(path, model.state.website)
            assertEquals(R.string.notifications_on_website, model.state.notice)
        }
        server.answer(list { put("actionUrl", JSONObject.NULL).put("read", true) }); model.reload()
        assertNull(model.state.website)
        model.open(model.state.items!!.first())
        assertEquals(R.string.notifications_no_screen, model.state.notice)
        assertNull(model.state.website)
        assertNull(model.target)
    }

    @Test fun theCountIsAskedForAloneAndAFailureIsQuiet() {
        server.answer(list); model.count()
        assertEquals("GET /api/notifications?filter=unread&limit=1", server.sent().line)
        assertEquals(2, model.state.unread)
        assertNull(model.state.items)
        server.drop(); model.count()
        assertEquals(2, model.state.unread)
        assertNull(model.state.failure)
    }

    @Test fun offlineKeepsTheListAndARefusalDoesNot() {
        loaded()
        server.drop(); model.reload()
        assertEquals(R.string.member_offline, model.state.failure)
        assertEquals(3, model.state.items!!.size)
        server.refuse("INTERNAL_ERROR", 500); model.reload()
        assertNotNull(model.state.failure)
        assertNull(model.state.items)
    }

    private companion object {
        const val DID = "did:plc:fictional-member"
        const val CHAT = "7d1f3c52-0000-4000-8000-000000000101"
        const val OFFER = "7d1f3c52-0000-4000-8000-000000000102"
        const val GROUP = "7d1f3c52-0000-4000-8000-000000000103"
        const val ARCHIVED = "7d1f3c52-0000-4000-8000-000000000104"
    }
}
