package org.example.patchwork.shell.auth

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/** [closing] marks a session that asked the server to close its account and has no answer yet. */
class NativeSession(val token: String, val expiresAt: Instant, val apiBase: String, val closing: Boolean = false) {
    override fun toString() = "NativeSession(redacted)"
}

interface SessionStore {
    fun read(): NativeSession?
    fun write(session: NativeSession)
    fun clear()
}

/** What the app keeps on this phone for one account, besides its session. */
interface AccountData {
    /** The person signed out, or closed or may have closed the account: delete it. */
    fun forget() {}
    /** [did] is signed in: delete anything that belongs to someone else. */
    fun keepOnly(did: String) {}
    /** The server ended the session, or its owner has to sign in again. Not called when a session just runs out. */
    fun ended() {}
}

/** Several features' data as one. */
fun accountData(vararg parts: AccountData) = object : AccountData {
    override fun forget() = parts.forEach(AccountData::forget)
    override fun keepOnly(did: String) = parts.forEach { it.keepOnly(did) }
    override fun ended() = parts.forEach(AccountData::ended)
}

/** What came back from a request to deactivate or delete the account. */
enum class Closure { CONFIRMED, REFUSED, SESSION_ENDED, UNANSWERED }

/** What a member screen may do with the session. Each call runs on its own and then reports on the main thread. */
interface AccountSession {
    /**
     * Runs [request], which asks the server to close the account. Once the server confirms, the session, the
     * account's data on this phone and the member screens are gone, and sign-in shows the message for [notice].
     */
    fun close(notice: String, request: () -> Closure, done: (Closure) -> Unit) {}
    /** Asks the server about the session. True when it still works, so the account is still open. */
    fun check(done: (Boolean) -> Unit) {}
    /** Ends the session so that its owner can sign in again. Their draft waits for them. [notice] says why at sign-in. */
    fun signInAgain(notice: String = SIGN_IN_AGAIN) {}
    /** Clears every member screen, because what they show may no longer be this member's to see. */
    fun startOver() {}
}

data class PolicyStatus(val version: String, val documents: List<String>, val required: Boolean)
/** [role] and [signedInAt] are what the server says about this session. Neither is proof of what it will allow. */
data class SessionIdentity(val did: String, val expiresAt: Instant, val role: String? = null, val signedInAt: Instant? = null)
class AuthFailure(val code: String) : Exception(code)

/** Sign-in messages for a person who has to prove again who they are: to delete the account, or to pause Patchwork. */
const val SIGN_IN_AGAIN = "SIGN_IN_AGAIN"
const val SIGN_IN_AGAIN_SERVICE = "SIGN_IN_AGAIN_SERVICE"

/** The account may be closed: the request had no answer, and the session has ended or cannot be checked. */
const val CLOSURE_UNCONFIRMED = "CLOSURE_UNCONFIRMED"

interface NativeAuthApi {
    val baseUrl: String
    fun start(handle: String, callback: String, state: String, challenge: String): String
    fun exchange(code: String, verifier: String, callback: String, state: String): NativeSession
    fun current(token: String, refresh: Boolean): SessionIdentity
    fun policy(token: String): PolicyStatus
    fun accept(token: String, policy: PolicyStatus): PolicyStatus
    fun logout(token: String)
}

enum class AuthPhase { SIGNED_OUT, BROWSER, CONSENT, READY, UNAVAILABLE }
data class AuthState(
    val phase: AuthPhase = AuthPhase.SIGNED_OUT,
    val did: String? = null,
    val policy: PolicyStatus? = null,
    val code: String? = null,
    val role: String? = null,
    val signedInAt: Instant? = null
)

/** Call serially off the UI thread. Pending PKCE material deliberately stays memory-only. */
class NativeAuth(
    private val api: NativeAuthApi,
    private val store: SessionStore,
    private val callback: String,
    private val data: AccountData = object : AccountData {},
    private val now: () -> Instant = Instant::now
) {
    private class Pending(val verifier: String, val state: String, val expiresAt: Instant)
    private var pending: Pending? = null
    @Volatile private var session: NativeSession? = null
    var state = AuthState()
        private set

    /** The credential for a member request, from any thread. Never keep or log it. */
    fun token(): String? = session?.takeIf { now().isBefore(it.expiresAt) }?.token

    /**
     * Reads the credential of the session active now, for that person's requests. It answers null once
     * someone else is signed in, so work begun by one person never continues as the next.
     */
    fun memberToken(): () -> String? {
        val own = session?.token
        return { token()?.takeIf { it == own } }
    }

    private fun random(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    fun begin(handle: String): String {
        check(session == null) { "Sign out before changing accounts" }
        pending = null
        state = AuthState()
        if (handle.isBlank() || handle.length > 253) throw AuthFailure("INVALID_HANDLE")
        val verifier = random()
        val appState = random()
        val challenge = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val authorization = api.start(handle.trim(), callback, appState, challenge)
        val uri = URI(authorization)
        if (uri.scheme != "https" || uri.host == null || uri.userInfo != null) throw AuthFailure("NATIVE_HANDOFF_INVALID")
        pending = Pending(verifier, appState, now().plusSeconds(600))
        state = AuthState(AuthPhase.BROWSER)
        return authorization
    }

    fun cancel() {
        pending = null
        state = AuthState(code = "SIGN_IN_CANCELLED")
    }

    fun complete(value: String) {
        val binding = pending ?: throw AuthFailure("SIGN_IN_INTERRUPTED")
        // Consume locally even when the callback/exchange fails. Never retry single-use codes.
        pending = null
        state = AuthState()
        val uri = URI(value)
        val target = URI(callback)
        if (uri.scheme != target.scheme || uri.rawAuthority != target.rawAuthority ||
            uri.rawPath != target.rawPath || uri.rawFragment != null || !now().isBefore(binding.expiresAt)) {
            throw AuthFailure("NATIVE_HANDOFF_INVALID")
        }
        val parts = (uri.rawQuery ?: "").split("&").map {
            val pair = it.split("=", limit = 2)
            if (pair.size != 2) throw AuthFailure("NATIVE_HANDOFF_INVALID")
            URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
        }
        val parameters = parts.toMap()
        if (parts.size != 2 || parameters.keys != setOf("state", "code") ||
            !MessageDigest.isEqual(parameters.getValue("state").toByteArray(), binding.state.toByteArray()) ||
            !Regex("[A-Za-z0-9_-]{43}").matches(parameters.getValue("code"))) throw AuthFailure("NATIVE_HANDOFF_INVALID")
        val obtained = api.exchange(parameters.getValue("code"), binding.verifier, callback, binding.state)
        // Sessions last an hour. This allows for a phone clock that is up to five minutes behind.
        if (obtained.apiBase != api.baseUrl || !now().isBefore(obtained.expiresAt) ||
            obtained.expiresAt.isAfter(now().plusSeconds(3600 + 300))) throw AuthFailure("NATIVE_HANDOFF_INVALID")
        session = obtained
        try { store.write(obtained) } catch (error: Exception) {
            try { api.logout(obtained.token) } catch (_: Exception) { /* Bounded server expiry still applies. */ }
            clear()
            throw AuthFailure("SESSION_STORAGE_UNAVAILABLE")
        }
        validate(false)
    }

    fun restore(refresh: Boolean = true) {
        pending = null
        state = AuthState()
        session = store.read()
        val saved = session ?: return
        if (saved.apiBase != api.baseUrl || !now().isBefore(saved.expiresAt)) {
            state = AuthState(code = end("SESSION_EXPIRED"))
            return
        }
        validate(refresh)
    }

    private fun validate(refresh: Boolean) {
        val saved = session ?: throw AuthFailure("SESSION_EXPIRED")
        val identity = api.current(saved.token, refresh)
        if (identity.expiresAt != saved.expiresAt || !now().isBefore(identity.expiresAt)) {
            throw AuthFailure(end("SESSION_EXPIRED"))
        }
        // The server still accepts the session, so the account was not closed.
        mark(closing = false)
        data.keepOnly(identity.did)
        val policy = api.policy(saved.token)
        state = AuthState(if (policy.required) AuthPhase.CONSENT else AuthPhase.READY, identity.did, policy,
            role = identity.role, signedInAt = identity.signedInAt)
    }

    fun accept(adult: Boolean, documentsAccepted: Boolean) {
        val policy = state.policy ?: throw AuthFailure("CURRENT_POLICY_CONSENT_REQUIRED")
        if (!adult || !documentsAccepted) throw AuthFailure("CURRENT_POLICY_CONSENT_REQUIRED")
        api.accept(session?.token ?: throw AuthFailure("SESSION_EXPIRED"), policy)
        // Re-read authority instead of assuming the POST authorized protected actions.
        validate(false)
    }

    /**
     * Runs [request], which asks the server to close the account. The mark is on the phone before the request
     * leaves, so an answer lost to a crash or a dead connection is still handled when the session next ends.
     */
    fun close(notice: String, request: () -> Closure): Closure {
        val before = session ?: return Closure.SESSION_ENDED
        mark(closing = true)
        val answer = request()
        when (answer) {
            Closure.CONFIRMED -> {
                data.forget()
                clear()
                state = AuthState(code = notice)
            }
            // This request closed nothing, but an earlier one without an answer may have.
            Closure.REFUSED, Closure.SESSION_ENDED -> mark(before.closing)
            Closure.UNANSWERED -> {}
        }
        return answer
    }

    private fun mark(closing: Boolean) {
        val saved = session?.takeIf { it.closing != closing } ?: return
        val marked = NativeSession(saved.token, saved.expiresAt, saved.apiBase, closing)
        session = marked
        try { store.write(marked) } catch (_: Exception) { /* The person's choice does not depend on this. */ }
    }

    fun logout() {
        data.forget()
        leave()
    }

    /** The same person comes back to prove who they are, so what is kept for them stays. */
    fun signInAgain(notice: String = SIGN_IN_AGAIN) {
        data.ended()
        leave(notice)
    }

    private fun leave(notice: String? = null) {
        val token = session?.token
        clear()
        state = AuthState(code = notice)
        try { if (token != null) api.logout(token) } catch (_: Exception) {
            state = AuthState(code = "LOCAL_LOGOUT_ONLY")
        }
    }

    fun failed(error: Exception) {
        pending = null
        var code = (error as? AuthFailure)?.code ?: "NATIVE_AUTH_FAILED"
        if (code in setOf("UNAUTHORIZED", "SESSION_EXPIRED", "ACCOUNT_DEACTIVATED", "FORBIDDEN")) code = end(code)
        else if (session?.closing == true) code = CLOSURE_UNCONFIRMED
        state = AuthState(if (session == null) AuthPhase.SIGNED_OUT else AuthPhase.UNAVAILABLE, code = code)
    }

    /**
     * Ends the session here and says why. A session that only ended or was refused keeps the account's data for its
     * next sign-in. If the account is or may be closed, what was kept for it goes too.
     */
    private fun end(code: String): String {
        val ending = session
        val closing = ending?.closing == true
        if (closing || ending != null && code == "ACCOUNT_DEACTIVATED") data.forget()
        else if (ending != null && now().isBefore(ending.expiresAt)) data.ended()
        clear()
        return if (closing) CLOSURE_UNCONFIRMED else code
    }

    private fun clear() {
        session = null
        pending = null
        state = AuthState()
        store.clear()
    }
}
