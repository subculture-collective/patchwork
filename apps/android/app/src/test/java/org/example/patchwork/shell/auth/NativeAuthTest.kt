package org.example.patchwork.shell.auth

import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MemorySessions : SessionStore {
    var value: NativeSession? = null
    override fun read() = value
    override fun write(session: NativeSession) { value = session }
    override fun clear() { value = null }
}

class FixtureAuthApi : NativeAuthApi {
    override val baseUrl = "https://api.example.test"
    val time = Instant.parse("2026-11-16T12:00:00Z")
    var did = "did:plc:account-one"
    var policy = PolicyStatus("2026-07-28", listOf("terms-of-use", "privacy-notice", "community-guidelines",
        "synthetic-data-disclosure", "location-sharing-consent"), true)
    var error: String? = null
    var appState = ""
    var challenge = ""
    var exchanges = 0
    var revocations = 0
    var checks = 0
    var refreshed = false
    var token = "s".repeat(43)
    override fun start(handle: String, callback: String, state: String, challenge: String): String {
        appState = state; this.challenge = challenge
        return "https://provider.example.test/authorize"
    }
    override fun exchange(code: String, verifier: String, callback: String, state: String): NativeSession {
        exchanges++
        assertEquals(challenge, Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        assertEquals(appState, state)
        error?.let { throw AuthFailure(it) }
        return NativeSession(token, time.plusSeconds(3600), baseUrl)
    }
    override fun current(token: String, refresh: Boolean): SessionIdentity {
        checks++; refreshed = refresh
        error?.let { throw AuthFailure(it) }
        return SessionIdentity(did, time.plusSeconds(3600))
    }
    override fun policy(token: String) = policy
    override fun accept(token: String, policy: PolicyStatus): PolicyStatus {
        assertEquals(this.policy.version, policy.version)
        this.policy = this.policy.copy(required = false)
        return this.policy
    }
    override fun logout(token: String) { revocations++; error?.let { throw AuthFailure(it) } }
}

class NativeAuthTest {
    private val api = FixtureAuthApi()
    private val store = MemorySessions()
    private var now = api.time
    private val redirect = "org.example.patchwork.shell.development.oauth://callback"
    private fun engine() = NativeAuth(api, store, redirect) { now }
    private fun callback(state: String = api.appState) = "$redirect?code=${"c".repeat(43)}&state=$state"
    private fun run(engine: NativeAuth, operation: () -> Unit) {
        try { operation() } catch (error: Exception) { engine.failed(error) }
    }
    private fun signedIn(): NativeAuth = engine().also {
        it.begin("member.test"); it.complete(callback())
    }

    @Test fun namedAuthJourneyGatesConsentRestoresRefreshesAndSwitchesAccount() {
        val first = signedIn()
        assertEquals(AuthPhase.CONSENT, first.state.phase)
        assertNotNull(store.value)
        run(first) { first.accept(false, true) }
        assertNotEquals(AuthPhase.READY, first.state.phase)
        first.restore()
        first.accept(true, true)
        assertEquals(AuthPhase.READY, first.state.phase)
        val restored = engine()
        restored.restore()
        assertTrue(api.refreshed)
        assertEquals("did:plc:account-one", restored.state.did)
        restored.logout()
        assertNull(store.value)
        assertNull(restored.state.did)
        assertEquals(1, api.revocations)
        api.did = "did:plc:account-two"
        restored.begin("other.test"); restored.complete(callback())
        assertEquals(api.did, restored.state.did)
    }

    @Test fun randomPkceAndAppStateChangeForEveryAttempt() {
        val auth = engine()
        auth.begin("member.test")
        val first = api.appState to api.challenge
        auth.cancel(); auth.begin("member.test")
        assertNotEquals(first.first, api.appState)
        assertNotEquals(first.second, api.challenge)
        assertEquals(43, api.appState.length)
        assertEquals(43, api.challenge.length)
    }

    @Test fun cancellationAndLateCallbackStaySignedOut() {
        val auth = engine()
        auth.begin("member.test")
        auth.cancel()
        run(auth) { auth.complete(callback()) }
        assertEquals("SIGN_IN_INTERRUPTED", auth.state.code)
        assertEquals(0, api.exchanges)
        assertNull(store.value)
    }

    @Test fun processDeathDoesNotRestorePendingVerifier() {
        engine().begin("member.test")
        val restarted = engine()
        restarted.restore()
        run(restarted) { restarted.complete(callback()) }
        assertEquals(AuthPhase.SIGNED_OUT, restarted.state.phase)
        assertEquals(0, api.exchanges)
    }

    @Test fun mismatchedDuplicateForeignAndExpiredCallbacksNeverExchange() {
        for (bad in listOf<(String) -> String>(
            { callback("wrong") }, { callback() + "&state=${api.appState}" },
            { callback().replace("callback?", "different?") }, { callback() + "#fragment" },
            { callback().replace("code=", "code=short") }
        )) {
            val auth = engine(); auth.begin("member.test")
            run(auth) { auth.complete(bad(api.appState)) }
            assertEquals(AuthPhase.SIGNED_OUT, auth.state.phase)
        }
        val expired = engine(); expired.begin("member.test"); now = now.plusSeconds(600)
        run(expired) { expired.complete(callback()) }
        assertEquals(0, api.exchanges)
    }

    @Test fun callbackCannotBeReplayedEvenWhenExchangeResponseIsLost() {
        val auth = engine(); auth.begin("member.test")
        api.error = "NATIVE_AUTH_FAILED"
        run(auth) { auth.complete(callback()) }
        run(auth) { auth.complete(callback()) }
        assertEquals(1, api.exchanges)
        assertNull(store.value)
    }

    @Test fun aPhoneClockUpToFiveMinutesBehindCanStillSignIn() {
        for ((behind, phase) in listOf(1L to AuthPhase.CONSENT, 300L to AuthPhase.CONSENT, 301L to AuthPhase.SIGNED_OUT)) {
            store.value = null
            now = api.time.minusSeconds(behind)
            val auth = engine(); auth.begin("member.test")
            run(auth) { auth.complete(callback()) }
            assertEquals("$behind seconds behind", phase, auth.state.phase)
        }
        assertNull(store.value)
    }

    @Test fun expiredAndWrongEnvironmentStoredCredentialsAreClearedWithoutNetwork() {
        for (saved in listOf(NativeSession("s".repeat(43), now, api.baseUrl),
            NativeSession("s".repeat(43), now.plusSeconds(3600), "https://other.test"))) {
            store.value = saved
            val auth = engine(); auth.restore()
            assertNull(store.value)
            assertEquals(AuthPhase.SIGNED_OUT, auth.state.phase)
        }
        assertEquals(0, api.checks)
    }

    @Test fun revokedSessionsClearIdentityWhileTransientFailuresDenyProtectedActions() {
        signedIn()
        api.error = "NATIVE_AUTH_FAILED"
        val transient = engine(); run(transient) { transient.restore() }
        assertEquals(AuthPhase.UNAVAILABLE, transient.state.phase)
        assertNull(transient.state.did)
        assertNotNull(store.value)
        api.error = "SESSION_EXPIRED"
        run(transient) { transient.restore() }
        assertEquals(AuthPhase.SIGNED_OUT, transient.state.phase)
        assertNull(store.value)
    }

    @Test fun logoutAlwaysClearsLocalStateWhenServerIsUnreachable() {
        val auth = signedIn(); api.error = "NATIVE_AUTH_FAILED"
        auth.logout()
        assertNull(store.value)
        assertNull(auth.state.did)
        assertEquals("LOCAL_LOGOUT_ONLY", auth.state.code)
    }

    @Test fun storageFailureRevokesNewSessionAndDoesNotExposeSignedInState() {
        val broken = object : SessionStore {
            override fun read(): NativeSession? = null
            override fun write(session: NativeSession) { error("Unavailable keystore") }
            override fun clear() {}
        }
        val auth = NativeAuth(api, broken, redirect) { now }
        auth.begin("member.test"); run(auth) { auth.complete(callback()) }
        assertEquals("SESSION_STORAGE_UNAVAILABLE", auth.state.code)
        assertNull(auth.state.did)
        assertEquals(1, api.revocations)
    }

    @Test fun workBegunByOnePersonNeverUsesTheNextPersonsSession() {
        val auth = signedIn()
        val first = auth.memberToken()
        assertEquals("s".repeat(43), first())
        auth.restore()
        assertEquals("s".repeat(43), first())
        auth.logout()
        assertNull(first())
        api.token = "t".repeat(43)
        auth.begin("other.test"); auth.complete(callback())
        assertNull(first())
        assertEquals("t".repeat(43), auth.memberToken()())
    }

    @Test fun onlySigningOutOrClosingDeletesWhatIsKeptForTheAccount() {
        signedIn()
        val events = mutableListOf<String>()
        val data = object : AccountData {
            override fun forget() { events += "forget" }
            override fun keepOnly(did: String) { events += "keep $did" }
            override fun ended() { events += "ended" }
        }
        fun restored(): NativeAuth {
            api.error = null
            store.value = NativeSession("s".repeat(43), api.time.plusSeconds(3600), api.baseUrl)
            events.clear()
            return NativeAuth(api, store, redirect, data) { now }.also { it.restore() }
        }
        // Signing in keeps only that account's data.
        restored()
        assertEquals(listOf("keep ${api.did}"), events)
        // An ended, refused or unreachable session deletes nothing. Only a refusal by the server is announced.
        for (code in listOf("SESSION_EXPIRED", "UNAUTHORIZED", "FORBIDDEN", "NATIVE_AUTH_FAILED")) {
            val auth = restored(); events.clear(); api.error = code
            run(auth) { auth.restore() }
            assertEquals(code, if (code == "NATIVE_AUTH_FAILED") emptyList() else listOf("ended"), events)
        }
        val expiring = restored(); events.clear(); now = api.time.plusSeconds(3600)
        expiring.restore()
        assertEquals(emptyList<String>(), events)
        now = api.time
        val leaving = restored(); events.clear()
        leaving.logout()
        assertEquals(listOf("forget"), events)
        val closing = restored(); events.clear()
        closing.close("CLOSED_FIXTURE") { Closure.CONFIRMED }
        assertEquals(listOf("forget"), events)
        assertEquals(AuthPhase.SIGNED_OUT, closing.state.phase)
        assertEquals("CLOSED_FIXTURE", closing.state.code)
        assertNull(store.value)
        // Someone who signs in again to prove who they are finds their draft.
        val returning = restored(); events.clear()
        returning.signInAgain()
        assertEquals(listOf("ended"), events)
        assertEquals("SIGN_IN_AGAIN", returning.state.code)
        assertNull(store.value)
        val refused = restored(); events.clear(); api.error = "ACCOUNT_DEACTIVATED"
        run(refused) { refused.restore() }
        assertEquals(listOf("forget"), events)
        // A sign-in that the server turns down is not the account whose data is kept.
        store.value = null; events.clear()
        val other = NativeAuth(api, store, redirect, data) { now }
        other.begin("member.test"); run(other) { other.complete(callback()) }
        assertEquals(emptyList<String>(), events)
    }

    /** A ready session, and whether what is kept for its account was deleted. */
    private inner class Closing {
        var forgotten = false
        private val data = object : AccountData { override fun forget() { forgotten = true } }
        fun start() = NativeAuth(api, store, redirect, data) { now }
        val auth: NativeAuth
        init {
            api.error = null
            api.policy = api.policy.copy(required = false)
            store.value = NativeSession("s".repeat(43), api.time.plusSeconds(3600), api.baseUrl)
            auth = start().also { it.restore() }
        }
        fun ask(answer: Closure) = auth.close("CLOSED_FIXTURE") {
            assertTrue("The mark must be saved before the request leaves", store.value!!.closing)
            answer
        }
    }

    @Test fun aLostAnswerToAClosureIsNeitherSuccessNorFailure() {
        val lost = Closing()
        lost.ask(Closure.UNANSWERED)
        assertEquals(AuthPhase.READY, lost.auth.state.phase)
        assertNotNull(store.value)
        assertFalse(lost.forgotten)
        // The server cannot be reached to ask.
        api.error = "NATIVE_AUTH_FAILED"
        run(lost.auth) { lost.auth.restore() }
        assertEquals(CLOSURE_UNCONFIRMED, lost.auth.state.code)
        assertEquals(AuthPhase.UNAVAILABLE, lost.auth.state.phase)
        assertFalse(lost.forgotten)
        // It refuses the session: the account may be closed, so nothing of it stays here.
        api.error = "SESSION_EXPIRED"
        run(lost.auth) { lost.auth.restore() }
        assertEquals(CLOSURE_UNCONFIRMED, lost.auth.state.code)
        assertEquals(AuthPhase.SIGNED_OUT, lost.auth.state.phase)
        assertTrue(lost.forgotten)
        assertNull(store.value)
    }

    @Test fun aRestartRemembersAClosureWithoutAnAnswer() {
        for (expired in listOf(false, true)) {
            now = api.time
            val lost = Closing()
            lost.ask(Closure.UNANSWERED)
            if (expired) now = now.plusSeconds(3600) else api.error = "UNAUTHORIZED"
            val restarted = lost.start()
            run(restarted) { restarted.restore() }
            assertEquals(CLOSURE_UNCONFIRMED, restarted.state.code)
            assertTrue(lost.forgotten)
            assertNull(store.value)
        }
    }

    @Test fun aSessionThatStillWorksMeansTheAccountIsOpen() {
        val lost = Closing()
        lost.ask(Closure.UNANSWERED)
        lost.auth.restore()
        assertFalse(store.value!!.closing)
        // From here on an ended session is only that.
        api.error = "SESSION_EXPIRED"
        run(lost.auth) { lost.auth.restore() }
        assertEquals("SESSION_EXPIRED", lost.auth.state.code)
        assertFalse(lost.forgotten)
    }

    @Test fun aRefusalClosesNothingButKeepsTheDoubtOfAnEarlierRequest() {
        for (refusal in listOf(Closure.REFUSED, Closure.SESSION_ENDED)) {
            val refused = Closing()
            refused.ask(refusal)
            assertFalse(store.value!!.closing)
            assertFalse(refused.forgotten)
            refused.ask(Closure.UNANSWERED)
            refused.ask(refusal)
            assertTrue(store.value!!.closing)
        }
        val signedOut = engine()
        assertEquals(Closure.SESSION_ENDED, signedOut.close("CLOSED_FIXTURE") { error("Nobody is signed in") })
    }
}
