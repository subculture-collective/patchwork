package org.example.patchwork.shell.links

import org.example.patchwork.shell.listing.CATALOG
import org.example.patchwork.shell.profile.fixture
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppLinksTest {
    private val shared = fixture("app-links")

    private fun rows(name: String) = shared.getJSONArray(name).let { rows -> List(rows.length()) { rows.getJSONObject(it) } }
    private fun expected(row: JSONObject): LinkTarget {
        val id = row.optString("id").ifEmpty { null }
        return when (val screen = row.getString("screen")) {
            "listing" -> LinkTarget.Listing(CATALOG + id!!)
            "request" -> LinkTarget.Request(id!!)
            "group" -> LinkTarget.Group(id!!)
            "inbox" -> LinkTarget.Inbox(id)
            "scheduling" -> LinkTarget.Scheduling(id!!)
            "chat" -> LinkTarget.Chat(id!!)
            "groups" -> LinkTarget.Groups
            "verification" -> LinkTarget.Verification
            "organizations" -> LinkTarget.Organizations
            "moderation" -> LinkTarget.Moderation
            "settings" -> LinkTarget.Settings
            "notifications" -> LinkTarget.Notifications
            else -> error("The shared list names a screen this test does not know: $screen")
        }
    }

    @Test fun everyLineOfTheSharedListOpensItsScreen() {
        for (row in rows("links")) {
            val path = pathOn(WEB, WEB + row.getString("path"))!!
            assertEquals(path, expected(row), publicTarget(path))
            // A notification may lead to a public page too.
            assertEquals(path, expected(row), notificationTarget(path))
        }
        for (row in rows("notifications")) {
            val path = row.getString("path")
            assertEquals(path, expected(row), notificationTarget(path))
            assertNull("$path is not for links from outside", publicTarget(path))
        }
        val browser = shared.getJSONArray("browser")
        for (index in 0 until browser.length()) assertNull(browser.getString(index), publicTarget(browser.getString(index)))
    }

    @Test fun aPathThatIsNotClearOpensNothing() {
        val id = "7d1f3c52-0000-4000-8000-000000000002"
        for (path in listOf("", "inbox", "//inbox", "https://example.test/inbox", "/inbox?connection=", "/inbox?connection=$id&connection=$id",
            "/chat", "/chat?conversation=me", "/scheduling", "/groups?group=", "/future?id=$id", "/chat/../inbox", "/%69nbox",
            "/inbox?connection=%zz", "/places/${"a".repeat(3000)}")) assertNull(path, notificationTarget(path))
    }

    @Test fun onlyTheConfiguredWebAddressCounts() {
        assertEquals("/groups?group=1", pathOn(WEB, "$WEB/groups?group=1#top"))
        assertEquals("/", pathOn(WEB, WEB))
        assertEquals("/places/a", pathOn(WEB, "HTTPS://Patchwork.Example.Test:443/places/a"))
        for (other in listOf("http://patchwork.example.test/places/a", "$WEB.evil.test/places/a", "$WEB:8443/places/a",
            "https://member@patchwork.example.test/places/a", "https://evil.test/$WEB/places/a", "mailto:a@example.test",
            "/places/a", "not a link", "https://patchwork.example.test\\@evil.test/")) assertNull(other, pathOn(WEB, other))
    }

    @Test fun anArrivalIsOnlyForTheMemberItReached() {
        val group = Arrival("/groups?group=7d1f3c52-0000-4000-8000-000000000001", did = ALICE)
        assertNotNull(group.targetFor(ALICE))
        assertNull(group.targetFor(BOB))
        assertNull(group.targetFor(null))
        // Nobody was signed in: whoever signs in next came for it.
        assertNotNull(group.copy(did = null).targetFor(BOB))
        // Everyone may read a listing.
        assertNotNull(Arrival("/places/hrsa-1618", did = ALICE).targetFor(BOB))
        assertNull(Arrival(notification = "7d1f3c52-0000-4000-8000-000000000101", did = ALICE).targetFor(ALICE))
    }

    private companion object {
        const val WEB = "https://patchwork.example.test"
        const val ALICE = "did:plc:alice"
        const val BOB = "did:plc:bob"
    }
}
