package org.example.patchwork.shell.privacy

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.posting.MemoryBytes
import org.example.patchwork.shell.posting.PostDraftStore
import org.example.patchwork.shell.posting.fictionalDraft
import org.example.patchwork.shell.profile.ProfileServer
import org.example.patchwork.shell.profile.coroutineScope
import org.example.patchwork.shell.profile.fixture
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The account requests against a fixture server, with the real session and draft rules behind them. */
class AccountPrivacyTest {
    private val server = ProfileServer()
    private val export = fixture("account-export")
    private val did = export.getJSONObject("subject").getString("did")
    private val refusals = fixture("account-closure-refusals")

    private val authApi = FixtureAuthApi().also { it.did = did; it.policy = it.policy.copy(required = false) }
    private val sessions = MemorySessions()
    private val draftFile = MemoryBytes()
    private val drafts = PostDraftStore(draftFile) { authApi.time }
    private fun start(): NativeAuth =
        NativeAuth(authApi, sessions, "fixture.oauth://callback", drafts) { authApi.time }.also(::restore)
    private fun restore(auth: NativeAuth) = try { auth.restore() } catch (error: Exception) { auth.failed(error) }
    private val auth: NativeAuth
    init {
        sessions.value = NativeSession(authApi.token, authApi.time.plusSeconds(3600), authApi.baseUrl)
        auth = start()
        drafts.save(did, fictionalDraft)
    }
    private val session = object : AccountSession {
        override fun close(notice: String, request: () -> Closure, done: (Closure) -> Unit) = done(auth.close(notice, request))
        override fun check(done: (Boolean) -> Unit) { restore(auth); done(auth.state.phase == AuthPhase.READY) }
        override fun signInAgain(notice: String) = auth.signInAgain(notice)
    }
    private val model = AccountPrivacyModel(server.api, did, session, server.scope(), Dispatchers.Unconfined)

    private class Document(val failing: Boolean = false, val removable: Boolean = true) : ExportFile {
        var content: ByteArray? = ByteArray(0)
        var onWrite: () -> Unit = {}
        override fun write(content: ByteArray) {
            this.content = if (failing) content.copyOf(content.size / 2) else content
            onWrite()
            if (failing) throw IOException("fictional full disk")
        }
        override fun discard(): Boolean { content = if (removable) null else ByteArray(0); return removable }
    }
    private fun export(file: Document?): Document? { model.picking(); model.picked(file); return file }
    private fun refuse(name: String) =
        refusals.getJSONObject(name).let { server.refuse(it.getString("code"), it.getInt("status")) }
    private fun askToDelete() { model.choose(CloseAccount.DELETE); model.understand(true); model.confirm() }

    @After fun stop() = server.stop()

    @Test fun anExportGoesOnlyToTheChosenFile() {
        server.answer(export)
        val file = export(Document())!!
        assertEquals("GET /api/account/export", server.sent().line)
        assertEquals(export.toString(), String(file.content!!))
        assertEquals(ExportResult(), model.state.export)
        assertNull(model.state.work)
        assertFalse(model.state.toString().contains("canary"))
    }

    @Test fun cancellingThePickerSendsNothing() {
        export(null)
        assertEquals(0, server.requests)
        assertNull(model.state.export)
        model.picking(); model.noPicker()
        assertEquals(EXPORT_NOT_WRITTEN, model.state.export!!.failure)
    }

    @Test fun anExportThatFailsLeavesNoFile() {
        val otherPerson = JSONObject(export.toString()).apply { getJSONObject("subject").put("did", "did:plc:fictional-other") }
        val cases = listOf<Pair<String, () -> Unit>>(
            "OFFLINE" to { server.drop() },
            "SESSION_EXPIRED" to { server.refuse("SESSION_EXPIRED", 401) },
            "REQUEST_FAILED" to { server.answer(MockResponse().setResponseCode(502).setBody("<html></html>")) },
            "OFFLINE" to { server.answer(MockResponse().setBody(export.toString()).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)) },
            "INVALID_RESPONSE" to { server.answer(MockResponse().setBody("<html>Sign in</html>")) },
            "INVALID_RESPONSE" to { server.answer(otherPerson) },
        )
        for ((code, answer) in cases) {
            answer()
            assertNull(code, export(Document())!!.content)
            assertEquals(ExportResult(code), model.state.export)
        }
    }

    @Test fun aHalfWrittenExportIsTakenBackAndALeftoverIsAnnounced() {
        server.answer(export)
        assertNull(export(Document(failing = true))!!.content)
        assertEquals(ExportResult(EXPORT_NOT_WRITTEN), model.state.export)
        server.answer(export)
        assertEquals(0, export(Document(failing = true, removable = false))!!.content!!.size)
        assertEquals(ExportResult(EXPORT_NOT_WRITTEN, leftover = true), model.state.export)
    }

    @Test fun signingOutDuringAnExportTakesTheFileBack() {
        server.answer(export)
        val file = Document().apply { onWrite = { model.coroutineScope().cancel() } }
        export(file)
        assertNull(file.content)
        server.answer(export)
        val unwritten = Document().apply { onWrite = { fail("Nobody waits for this export") } }
        assertEquals(EXPORT_INTERRUPTED, saveExport(server.api, did, unwritten) { false }.failure)
        assertNull(unwritten.content)
    }

    @Test fun aFileChosenForAnEarlierPersonOrProcessIsNeverFilled() {
        val file = Document()
        model.picked(file)
        assertNull(file.content)
        assertEquals(0, server.requests)
        assertEquals(EXPORT_INTERRUPTED, model.state.export!!.failure)
    }

    @Test fun deactivatingAndDeletingAreSeparateRequestsAndDeletingNeedsConsent() {
        model.confirm()
        model.choose(CloseAccount.DELETE)
        model.confirm()
        assertEquals(0, server.requests)
        model.understand(true)
        refuse("confirmationMissing")
        model.confirm()
        val delete = server.sent()
        assertEquals("POST /api/account/delete", delete.line)
        assertEquals("""{"confirmDeletion":true}""", delete.body.toString())
        assertEquals(CloseStep.REFUSED, model.state.step)
        model.choose(CloseAccount.DEACTIVATE)
        assertFalse(model.state.understood)
        server.answer(fixture("account-closed"))
        model.confirm()
        val deactivate = server.sent()
        assertEquals("POST /api/account/deactivate", deactivate.line)
        assertEquals("{}", deactivate.body.toString())
        assertNotEquals(delete.key, deactivate.key)
    }

    @Test fun aConfirmedClosureClearsTheSessionAndTheDraft() {
        for (action in CloseAccount.entries) {
            sessions.value = NativeSession(authApi.token, authApi.time.plusSeconds(3600), authApi.baseUrl)
            restore(auth)
            drafts.save(did, fictionalDraft)
            assertNotNull(draftFile.content)
            // A repeat of an accepted request can have the short answer.
            server.answer(if (action == CloseAccount.DELETE) fixture("account-closed") else JSONObject().put("status", "deactivated"))
            model.choose(action); model.understand(true); model.confirm()
            assertEquals(action.notice, auth.state.code)
            assertTrue(closesAccount(auth.state.code))
            assertEquals(AuthPhase.SIGNED_OUT, auth.state.phase)
            assertNull(sessions.value)
            assertNull(draftFile.content)
            assertEquals(AccountPrivacyState(), model.state)
        }
    }

    @Test fun anOldSignInAsksForANewOneAndKeepsTheDraft() {
        refuse("signInNotRecent")
        askToDelete()
        assertEquals(CloseStep.REFUSED, model.state.step)
        assertEquals(STEP_UP, model.state.refusal)
        assertFalse(sessions.value!!.closing)
        model.signInAgain()
        assertNull(sessions.value)
        assertEquals("SIGN_IN_AGAIN", auth.state.code)
        assertFalse(closesAccount(auth.state.code))
        assertNotNull(draftFile.content)
    }

    @Test fun everyUnclearAnswerLeavesTheOutcomeOpen() {
        val unclear = listOf<() -> Unit>(
            { server.drop() },
            { server.refuse("INTERNAL_ERROR", 500) },
            { server.answer(MockResponse().setResponseCode(504).setBody("<html></html>")) },
            { server.answer(MockResponse().setResponseCode(401).setBody("<html></html>")) },
            { server.answer(MockResponse().setBody("<html></html>")) },
            { server.answer(JSONObject().put("status", "future-status")) },
        )
        for (answer in unclear) {
            answer()
            assertEquals(Closure.UNANSWERED, requestClose(server.api, CloseAccount.DELETE, "fixture-key").closure)
        }
        for ((code, status, closure) in listOf(Triple("SESSION_EXPIRED", 401, Closure.SESSION_ENDED),
            Triple("ACCOUNT_DEACTIVATED", 401, Closure.SESSION_ENDED), Triple("RATE_LIMITED", 429, Closure.REFUSED),
            Triple("MAINTENANCE_MODE_ACTIVE", 503, Closure.REFUSED))) {
            server.refuse(code, status)
            assertEquals(code, closure, requestClose(server.api, CloseAccount.DELETE, "fixture-key").closure)
        }
    }

    @Test fun aLostAnswerKeepsTheSessionAndRepeatsTheSameRequest() {
        server.drop()
        askToDelete()
        val first = server.sent()
        assertEquals(CloseStep.UNKNOWN, model.state.step)
        assertTrue(sessions.value!!.closing)
        assertNotNull(draftFile.content)
        // It cannot be swapped or dismissed as if nothing had happened.
        model.choose(null); model.choose(CloseAccount.DEACTIVATE)
        assertEquals(CloseAccount.DELETE, model.state.choice)
        // Maintenance refuses the repeat without looking at the account.
        server.refuse("MAINTENANCE_MODE_ACTIVE", 503)
        model.confirm()
        assertEquals(first.key, server.sent().key)
        assertEquals(CloseStep.UNKNOWN, model.state.step)
        assertTrue(sessions.value!!.closing)
        server.answer(fixture("account-closed"))
        model.confirm()
        assertEquals(first.key, server.sent().key)
        assertEquals(CloseAccount.DELETE.notice, auth.state.code)
        assertNull(draftFile.content)
    }

    @Test fun checkingAfterALostAnswerTellsAnOpenAccountFromOneThatMayBeClosed() {
        server.drop()
        askToDelete()
        model.check()
        assertEquals(CloseStep.STILL_OPEN, model.state.step)
        assertFalse(sessions.value!!.closing)
        server.drop()
        model.confirm()
        authApi.error = "SESSION_EXPIRED"
        model.check()
        assertEquals(CLOSURE_UNCONFIRMED, auth.state.code)
        assertTrue(closesAccount(auth.state.code))
        assertNull(sessions.value)
        assertNull(draftFile.content)
    }

    @Test fun aRestartAfterALostAnswerClearsWhatIsKeptOnceTheSessionIsRefused() {
        server.drop()
        askToDelete()
        authApi.error = "UNAUTHORIZED"
        assertEquals(CLOSURE_UNCONFIRMED, start().state.code)
        assertNull(sessions.value)
        assertNull(draftFile.content)
    }

    @Test fun aSessionThatEndedFirstDoesNotCloseTheAccount() {
        server.refuse("SESSION_EXPIRED", 401)
        askToDelete()
        assertEquals(CloseStep.REFUSED, model.state.step)
        authApi.error = "SESSION_EXPIRED"
        restore(auth)
        assertEquals("SESSION_EXPIRED", auth.state.code)
        assertNotNull(draftFile.content)
    }
}
