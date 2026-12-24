package org.example.patchwork.shell.notifications

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.example.patchwork.shell.auth.AccountData
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.storage.ProtectedBytes
import org.json.JSONObject

/** Why this phone cannot get notifications at all. */
enum class PushObstacle { NOT_IN_BUILD, NO_SERVICES }

/** What the phone and its notification service can do. Only [token] and [deleteToken] contact that service, and both block. */
interface PushPhone {
    val obstacle: PushObstacle?
    /** The person allowed notifications and has not turned them off in the phone's settings. */
    val allowed: Boolean
    fun token(): String
    fun deleteToken()
    /** While off, nothing that still arrives is received or shown. Works without a connection. */
    fun listen(on: Boolean)
    /** Takes away the notifications already shown. */
    fun clearShown()
}

/** The service on the phone did not answer. */
const val PUSH_SERVICE_UNAVAILABLE = "PUSH_SERVICE_UNAVAILABLE"

/**
 * This phone's registration for notifications, and the one account it belongs to. Only that member's own choice in
 * the app starts it. Whatever ends the account's stay on the phone goes in this order: stop listening, which needs
 * no connection, then forget the owner, then delete the token. A token that could not be deleted is tried again
 * whenever the app starts, and before the next one is made.
 */
class PushInstallation(private val file: ProtectedBytes, private val phone: PushPhone,
    private val tokens: ExecutorService = Executors.newSingleThreadExecutor()) : AccountData {
    /** [token]: the service was asked for one. [stale]: it must not be used any more and may still exist. */
    private data class Saved(val id: String? = null, val owner: String? = null, val token: Boolean = false,
        val stale: Boolean = false)

    @Volatile private var saved = Saved()
        set(value) { field = value; owner = value.owner; listening = value.owner != null && value.token && !value.stale }
    private val loaded by lazy { saved = read() }

    /** The member who turned notifications on. */
    var owner by mutableStateOf<String?>(null)
        private set
    /** Notifications for [owner] can arrive now. That stays so when the session just runs out, as on the website. */
    var listening by mutableStateOf(false)
        private set
    /** What the server said last about this registration; null until it has answered since the app started. */
    var registered by mutableStateOf<Registered?>(null)
        private set
    /** Counts new tokens from the service, so that an open app registers again. */
    var renewals by mutableIntStateOf(0)
        private set
    /** Counts messages that arrived while the app was open. */
    var arrivals by mutableIntStateOf(0)
        private set

    val obstacle get() = phone.obstacle
    val allowed get() = phone.allowed

    /** Call first, when the app starts: nothing listens without an owner, and a token left behind goes now if it can. */
    fun start() {
        loaded
        phone.listen(listening)
        if (saved.stale) deleteLater()
    }

    /** Whose notification the person tapped. It may be read before [start]. */
    fun recipient(): String? { loaded; return owner }

    /** Call only after the member asked for it and the phone allows it. Undone when it does not succeed. */
    fun turnOn(did: String, api: NotificationsApi) {
        try {
            own(did)
            phone.listen(true)
            // The server registers a phone only for an account that wants push.
            api.choose("push", true)
            register(did, api)
        } catch (failure: Exception) {
            if (owner == did) forget()
            throw failure as? MemberFailure ?: MemberFailure(PUSH_SERVICE_UNAVAILABLE)
        }
    }

    /** Removes this phone only. The account's choice stays, because it also covers its other phones and browsers. */
    fun turnOff(did: String, api: NotificationsApi) {
        val id = synchronized(this) { saved.id.takeIf { owner == did } } ?: return
        forget()
        // Nothing arrives any more, also when this fails: the server drops a phone whose token is gone.
        try { api.unregister(id) } catch (_: MemberFailure) { }
    }

    /** Tells the server this phone's current token. Does nothing for a member who did not turn this on. */
    fun register(did: String, api: NotificationsApi) {
        if (owner != did || phone.obstacle != null) return
        try {
            try { send(did, api) } catch (failure: MemberFailure) {
                // Another account still holds this token, for example after a restored phone. A new one is free.
                if (failure.code != "INSTALLATION_OWNERSHIP_CONFLICT") throw failure
                synchronized(this) { save(saved.copy(token = false, stale = true)) }
                send(did, api)
            }
        } catch (failure: MemberFailure) {
            // Push was turned off for the whole account somewhere else.
            if (failure.code == "PUSH_OPT_IN_REQUIRED" && owner == did) forget()
            throw failure
        }
    }

    private fun send(did: String, api: NotificationsApi) {
        val token = try {
            tokens.submit(Callable {
                deleteStale()
                val wanted = synchronized(this) { (owner == did).also { if (it) save(saved.copy(token = true)) } }
                if (wanted) phone.token() else null
            }).get()
        } catch (_: ExecutionException) { throw MemberFailure(PUSH_SERVICE_UNAVAILABLE) }
        // The member may have signed out while the phone waited for its service.
        val id = synchronized(this) { saved.id.takeIf { owner == did } } ?: return
        val answer = api.register(id, token ?: return)
        synchronized(this) { if (saved.id == id) registered = answer }
    }

    /** Before sign-out, while the session still works. The sign-out itself goes on whatever happens here. */
    fun signOut(did: String?, api: NotificationsApi) {
        val id = synchronized(this) { saved.id.takeIf { owner != null && owner == did } } ?: return
        phone.listen(false)
        val removal = Thread { try { api.unregister(id) } catch (_: Exception) { /* The server also removes it with the session. */ } }
        removal.start()
        removal.join(SIGN_OUT_WAIT_MS)
    }

    @Synchronized override fun forget() {
        if (saved.id == null) return
        phone.listen(false)
        phone.clearShown()
        registered = null
        keep(if (saved.token || saved.stale) Saved(stale = true) else Saved())
        deleteLater()
    }

    override fun keepOnly(did: String) {
        if (owner == did) phone.listen(true) else forget()
    }

    /** The same member may come back, so the choice stays, but nothing arrives until then. */
    @Synchronized override fun ended() {
        if (saved.id == null) return
        phone.listen(false)
        phone.clearShown()
        registered = null
        keep(saved.copy(token = false, stale = saved.token || saved.stale))
        deleteLater()
    }

    fun renewed() { renewals++ }
    /** A message arrived while the app was open. False when nobody here wants it. */
    fun arrived(): Boolean { loaded; return listening.also { if (it) arrivals++ } }

    @Synchronized private fun own(did: String) {
        // The ID is a secret between this app and the server, so another owner never gets the same one.
        save(saved.copy(id = saved.id.takeIf { owner == did } ?: UUID.randomUUID().toString(), owner = did))
    }

    private fun deleteLater(): Future<*> = tokens.submit { try { deleteStale() } catch (_: Exception) { /* [start] tries again. */ } }

    /** Runs on [tokens], so a token is never deleted while the next one is being made. */
    private fun deleteStale() {
        if (!saved.stale) return
        phone.deleteToken()
        synchronized(this) { save(saved.copy(stale = false)) }
    }

    /** Ending must not fail because the phone cannot save. Without a record there is no owner either. */
    private fun keep(next: Saved) = try { save(next) } catch (_: Exception) {
        try { file.delete() } catch (_: Exception) { /* Nothing more can be done here. */ }
    }

    private fun save(next: Saved) {
        saved = next
        if (next == Saved()) file.delete()
        else file.write(JSONObject().putOpt("id", next.id).putOpt("owner", next.owner).put("token", next.token)
            .put("stale", next.stale).toString().toByteArray(Charsets.UTF_8))
    }

    /** A record that cannot be read has no owner. Its token, if any, still has to go. */
    private fun read(): Saved = try {
        file.read()?.let { content ->
            val json = JSONObject(String(content, Charsets.UTF_8))
            Saved(json.optString("id").ifEmpty { null }, json.optString("owner").ifEmpty { null },
                json.getBoolean("token"), json.getBoolean("stale"))
        } ?: Saved()
    } catch (_: Exception) { Saved(stale = true) }

    /** For tests: waits until every token request so far is done. */
    internal fun settle() { tokens.submit {}.get(10, TimeUnit.SECONDS) }

    private companion object { const val SIGN_OUT_WAIT_MS = 5_000L }
}
