package org.example.patchwork.shell.member

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MemberApiTest {
    private val server = MockWebServer()
    private val session = "s".repeat(43)
    private var refusals = 0
    private fun api(token: String? = session) = MemberApi(server.url("/api").toString(), { token }, { refusals++ })
    private fun answer(status: Int, body: String) = server.enqueue(MockResponse().setResponseCode(status).setBody(body)
        .addHeader("Set-Cookie", "patchwork_session=fictional; Path=/"))
    private fun failure(call: () -> Unit): MemberFailure = assertThrows(MemberFailure::class.java) { call() }

    @After fun stop() = server.shutdown()

    @Test fun readsAndChangesCarryTheSessionButNoCookies() {
        answer(200, """{"ok":true}""")
        answer(200, "")
        assertTrue(api().get("/groups", mapOf("q" to "a b&c")).getBoolean("ok"))
        assertEquals(0, api().send("POST", "/groups", JSONObject().put("name", "Fictional"), "retry-key-1").length())
        val read = server.takeRequest()
        assertEquals("/api/groups?q=a%20b%26c", read.path)
        assertEquals("Bearer $session", read.getHeader("Authorization"))
        assertNull(read.getHeader("Idempotency-Key"))
        val change = server.takeRequest()
        assertEquals("retry-key-1", change.getHeader("Idempotency-Key"))
        assertEquals("Fictional", JSONObject(change.body.readUtf8()).getString("name"))
        assertNull(change.getHeader("Cookie"))
    }

    @Test fun refusalsKeepTheServerCodeAndNothingElse() {
        answer(409, """{"error":{"code":"GROUP_CLOSED","message":"private canary"}}""")
        answer(400, """{"error":{"code":"private canary"}}""")
        answer(502, "<html>private canary</html>")
        answer(200, "private canary")
        val refused = failure { api().get("/groups") }
        assertEquals("GROUP_CLOSED", refused.code)
        assertEquals(409, refused.status)
        assertFalse(refused.toString().contains("canary"))
        assertEquals("REQUEST_FAILED", failure { api().get("/groups") }.code)
        assertEquals("REQUEST_FAILED", failure { api().get("/groups") }.code)
        assertEquals("INVALID_RESPONSE", failure { api().get("/groups") }.code)
        assertEquals(0, refusals)
    }

    @Test fun anEndedSessionOrNewPolicyMakesTheAppCheckWhoIsSignedIn() {
        answer(401, """{"error":{"code":"SESSION_EXPIRED"}}""")
        answer(403, """{"error":{"code":"CURRENT_POLICY_CONSENT_REQUIRED"}}""")
        answer(403, """{"error":{"code":"FORBIDDEN"}}""")
        assertEquals("SESSION_EXPIRED", failure { api().get("/inbox") }.code)
        assertEquals("CURRENT_POLICY_CONSENT_REQUIRED", failure { api().get("/inbox") }.code)
        assertEquals(2, refusals)
        assertEquals("FORBIDDEN", failure { api().get("/inbox") }.code)
        assertEquals(2, refusals)
        assertEquals("SESSION_EXPIRED", failure { api(token = null).get("/inbox") }.code)
        assertEquals(3, refusals)
        assertEquals(3, server.requestCount)
    }

    @Test fun anUnreachableServerIsReportedAsOffline() {
        val unreachable = api()
        server.shutdown()
        assertEquals("OFFLINE", failure { unreachable.get("/inbox") }.code)
    }

    @Test fun screensAreClearedWhenThePersonChangesButNotWhileTheSessionIsUnchecked() {
        var cleared = 0
        fun ready(did: String) = AuthState(AuthPhase.READY, did)
        fun Member?.then(state: AuthState) = after(state) { did -> Member(did, api()).also {
            it.viewModelStore.put("screen", object : androidx.lifecycle.ViewModel() { override fun onCleared() { cleared++ } })
        } }
        val first = null.then(ready("did:example:one"))
        assertSame(first, first.then(ready("did:example:one")))
        assertSame(first, first.then(AuthState(AuthPhase.UNAVAILABLE, code = "NATIVE_AUTH_FAILED")))
        assertEquals(0, cleared)
        assertEquals("did:example:two", first.then(ready("did:example:two"))?.did)
        assertEquals(1, cleared)
        assertNull(null.then(ready("did:example:one")).then(AuthState(code = "SESSION_EXPIRED")))
        assertEquals(2, cleared)
        assertNull(null.then(AuthState(AuthPhase.CONSENT, "did:example:one")))
        // New policies close the screens of someone who was already signed in.
        assertNull(null.then(ready("did:example:one")).then(AuthState(AuthPhase.CONSENT, "did:example:one")))
        assertEquals(3, cleared)
    }

    @Test fun startingOverClearsTheScreensButNotWhatIsKeptUntilSignOut() {
        val cleared = mutableListOf<String>()
        fun model(name: String) = object : androidx.lifecycle.ViewModel() { override fun onCleared() { cleared += name } }
        val first = Member("did:example:one", api())
        first.viewModelStore.put("screen", model("screen"))
        first.kept.viewModelStore.put("answer", model("answer"))
        val again = first.renewed()
        assertNotSame(first, again)
        assertEquals("did:example:one", again.did)
        assertEquals(listOf("screen"), cleared)
        assertSame(first.kept.viewModelStore, again.kept.viewModelStore)
        assertNull(again.after(AuthState()) { error("nobody signs in") })
        assertEquals(listOf("screen", "answer"), cleared)
    }

    @Test fun aRefusalBecauseOfAPauseIsPassedOnButDoesNotQuestionTheSession() {
        var pauses = 0
        answer(503, """{"error":{"code":"MAINTENANCE_MODE_ACTIVE"}}""")
        val paused = MemberApi(server.url("/api").toString(), { session }, { refusals++ }, { pauses++ })
        assertEquals("MAINTENANCE_MODE_ACTIVE", failure { paused.send("POST", "/groups", JSONObject(), "key-1") }.code)
        assertEquals(1, pauses)
        assertEquals(0, refusals)
    }

    @Test fun aDownloadKeepsTheServersBytesAndRefusesLikeEveryOtherRequest() {
        val large = """{"text":"${"ñ".repeat(700_000)}"}"""
        answer(200, large)
        answer(401, """{"error":{"code":"SESSION_EXPIRED"}}""")
        answer(502, "<html>private canary</html>")
        answer(200, "x".repeat(16 * 1024 * 1024 + 1))
        assertArrayEquals(large.toByteArray(), api().download("/account/export"))
        assertEquals("Bearer $session", server.takeRequest().getHeader("Authorization"))
        assertEquals("SESSION_EXPIRED", failure { api().download("/account/export") }.code)
        assertEquals(1, refusals)
        assertEquals("REQUEST_FAILED", failure { api().download("/account/export") }.code)
        assertEquals("INVALID_RESPONSE", failure { api().download("/account/export") }.code)
    }
}
