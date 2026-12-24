package org.example.patchwork.shell.offers

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText
import org.example.patchwork.shell.posting.limit
import org.example.patchwork.shell.posting.refused

/**
 * [uri] is the open post, or null for the list. [mine] is missing until the server has sent it and after
 * it could not be read again; nothing can be answered or decided without it.
 */
data class OffersState(
    val mine: Coordination? = null, val titles: Map<String, String> = emptyMap(),
    val uri: String? = null, val owner: Boolean = false, val post: AidPost? = null, val gone: Boolean = false,
    val note: String = "", val needsProfile: Boolean = false,
    val languages: String = "", val needs: String = "", val suggestions: List<Suggestion>? = null,
    /** The public listing open from a suggestion. */
    val listing: String? = null,
    val busy: Boolean = false, @StringRes val loadFailure: Int? = null, @StringRes val notice: Int? = null) {
    // It holds private notes, and this may reach a log.
    override fun toString() = "OffersState(redacted)"
}

/** Why the open post cannot be answered here. The server checks everything again and has the last word. */
enum class Closed { DEMO, ENDED, UNKNOWN }

fun AidPost.closed(): Closed? = when {
    origin == "synthetic" -> Closed.DEMO
    type !in setOf("request", "offer") -> Closed.UNKNOWN
    status == "open" -> null
    // Several people can help with one request, so it may still have room. Only its owner and the server know.
    status == "in-progress" -> Closed.ENDED.takeIf { type == "offer" }
    status in setOf("resolved", "closed") -> Closed.ENDED
    else -> Closed.UNKNOWN
}

interface OffersActions {
    fun reload()
    fun open(uri: String?)
    fun note(value: String)
    fun respond()
    fun decide(offer: Offer, decision: Decision)
    fun setCapacity(places: Int)
    fun closePickup()
    fun search(languages: String, needs: String)
    fun suggest()
    fun listing(uri: String?)
}

class OffersViewModel(
    private val api: OffersApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), OffersActions {
    var state by mutableStateOf(OffersState())
        private set
    // The server applies a key once, so a retry of the same change repeats its key.
    private val keys = mutableMapOf<String, String>()
    private var next: String? = null
    private var waiting = false

    override fun reload() = work { refresh() }

    /** While a change runs, the post opens as soon as that change is settled. */
    override fun open(uri: String?) {
        if (state.busy) {
            next = uri
            waiting = true
            return
        }
        state = if (uri == state.uri) state.copy(listing = null)
            else OffersState(state.mine, state.titles, uri, owner = uri != null && api.owns(uri))
        reload()
    }

    override fun note(value: String) { if (!state.busy) state = state.copy(note = value.limit(NOTE_LENGTH)) }

    override fun respond() {
        val post = state.post ?: return
        val mine = state.mine ?: return
        if (state.owner || post.closed() != null || mine.standing(post.uri) != null) return
        val note = state.note.trim().ifEmpty { null }
        val asking = post.type == "offer"
        work {
            state = state.copy(needsProfile = false)
            change("respond:${post.uri}:$note", if (asking) R.string.offers_ask_sent else R.string.offers_sent,
                { it.standing(post.uri) != null }) { api.respond(post.uri, note, it) }
            if (state.mine?.standing(post.uri) != null) state = state.copy(note = "")
        }
    }

    override fun decide(offer: Offer, decision: Decision) {
        if (state.mine?.offers?.any { it.id == offer.id && it.pending } != true) return
        work {
            change("${decision.wire}:${offer.id}", when (decision) {
                Decision.ACCEPT -> R.string.offers_accepted
                Decision.DECLINE -> R.string.offers_declined
                Decision.WITHDRAW -> R.string.offers_withdrawn
            }, { mine -> mine.offers.any { it.id == offer.id && it.status == decision.status } }) {
                api.decide(offer.id, decision, it)
            }
        }
    }

    override fun setCapacity(places: Int) {
        val pickup = state.uri?.let { state.mine?.pickup(it) } ?: return
        if (!pickup.open || places !in pickup.places) return
        work {
            change("pickup:${pickup.uri}:$places", R.string.offers_places_saved,
                { mine -> mine.pickup(pickup.uri)?.let { it.configured && it.capacity == places } == true }) {
                api.setCapacity(pickup.uri, places, it)
            }
        }
    }

    override fun closePickup() {
        val pickup = state.uri?.let { state.mine?.pickup(it) } ?: return
        if (!pickup.canClose) return
        work {
            change("close:${pickup.uri}", R.string.offers_pickup_closed, { it.pickup(pickup.uri)?.finished == true }) {
                api.closePickup(pickup.uri, it)
            }
        }
    }

    override fun search(languages: String, needs: String) {
        if (!state.busy) state = state.copy(languages = languages.limit(SEARCH_LENGTH), needs = needs.limit(SEARCH_LENGTH))
    }

    override fun suggest() {
        val uri = state.uri ?: return
        if (state.mine?.pickup(uri)?.open != true) return
        val languages = words(state.languages)
        val needs = words(state.needs)
        if (languages.size > 10 || languages.any { it.length !in 2..16 } || needs.size > 10 || needs.any { it.length > 80 }) {
            state = state.copy(suggestions = null, notice = R.string.offers_search_invalid)
            return
        }
        work {
            state = state.copy(suggestions = null)
            var found: List<Suggestion>? = null
            val failure = send("suggest:$uri:$languages:$needs") { found = api.suggestions(uri, languages, needs, it) }
            when {
                failure == null -> state = state.copy(suggestions = found)
                failure.refused -> { refresh(); state = state.copy(notice = offersRefusalText(failure.code)) }
                else -> state = state.copy(notice = memberFailureText(failure.code))
            }
        }
    }

    override fun listing(uri: String?) { state = state.copy(listing = uri) }

    /**
     * Makes a change, reads everything again and says what happened. [landed] checks the server's list, because
     * an answer can get lost on the way, and a repeated key can bring back an answer that is no longer true.
     */
    private suspend fun change(name: String, @StringRes done: Int, landed: (Coordination) -> Boolean, request: (String) -> Unit) {
        val failure = send(name, request)
        refresh()
        val mine = state.mine
        val notice = when {
            failure?.refused == true -> offersRefusalText(failure.code)
            mine == null -> if (failure == null) done else R.string.offers_unconfirmed
            landed(mine) -> { keys.remove(name); done }
            failure == null -> R.string.offers_changed
            else -> R.string.offers_unconfirmed
        }
        state = state.copy(notice = notice, needsProfile = failure?.code == PROFILE_REQUIRED)
    }

    /** Null when the server confirmed the change. The key is forgotten once the server has answered for it. */
    private suspend fun send(name: String, request: (String) -> Unit): MemberFailure? {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        return try {
            withContext(io) { request(key) }
            keys.remove(name)
            null
        } catch (failure: MemberFailure) {
            if (failure.refused) keys.remove(name)
            failure
        }
    }

    /** Runs one thing at a time. Signing out cancels it before its next request. */
    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch {
            block()
            state = state.copy(busy = false)
            if (waiting) {
                waiting = false
                open(next)
            }
        }
    }

    private suspend fun refresh() {
        val uri = state.uri
        try {
            val mine = withContext(io) { api.mine() }
            val post = uri?.let { withContext(io) { api.post(it) } }
            // Titles only make the list easier to read, so it does not wait on them being there.
            val titles = if (uri != null) state.titles else
                try { withContext(io) { api.titles() } } catch (_: MemberFailure) { state.titles }
            state = state.copy(mine = mine, post = post, gone = uri != null && post == null, titles = titles,
                suggestions = null, loadFailure = null)
        } catch (failure: MemberFailure) {
            // What was shown may be out of date, so nothing on it can be decided until it loads again.
            state = state.copy(mine = null, post = null, gone = false, suggestions = null,
                loadFailure = memberFailureText(failure.code))
        }
    }

    private companion object {
        const val NOTE_LENGTH = 1000
        const val SEARCH_LENGTH = 1000
        const val PROFILE_REQUIRED = "ACTIVE_VOLUNTEER_PROFILE_REQUIRED"
    }
}

private fun words(value: String) = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }

/** Places that can be set: never fewer than are already taken. */
val Pickup.places get() = maxOf(1, occupied)..20
val Pickup.canClose get() = open && configured && active == 0

/** Why the server said no. Nothing was changed. */
@StringRes
internal fun offersRefusalText(code: String): Int = when (code) {
    "SELF_OFFER_FORBIDDEN", "SELF_ASK_FORBIDDEN" -> R.string.offers_refused_own
    "DEMO_COORDINATION_FORBIDDEN" -> R.string.offers_refused_demo
    "REQUEST_NOT_AVAILABLE", "MATCH_REQUEST_CLOSED" -> R.string.offers_refused_closed
    "REQUEST_NOT_FOUND" -> R.string.offers_gone
    "PARTICIPANT_DEACTIVATED" -> R.string.offers_refused_deactivated
    "PARTICIPANTS_BLOCKED" -> R.string.offers_refused_blocked
    "COORDINATION_QUARANTINED" -> R.string.offers_refused_moderation
    "ACTIVE_VOLUNTEER_PROFILE_REQUIRED" -> R.string.offers_refused_profile
    "OFFER_ALREADY_OPEN" -> R.string.offers_refused_already
    "OFFER_NOT_PENDING", "OFFER_NOT_FOUND" -> R.string.offers_refused_stale
    "OFFER_EXPIRED" -> R.string.offers_refused_expired
    "PICKUP_FULL" -> R.string.offers_refused_full
    "HELPER_ALREADY_COMMITTED" -> R.string.offers_refused_committed
    "CAPACITY_BELOW_COMMITMENTS" -> R.string.offers_refused_capacity
    "PICKUP_HAS_ACTIVE_HELPERS" -> R.string.offers_refused_active
    "LEGACY_ARRANGEMENT_ACTIVE" -> R.string.offers_refused_legacy
    "PICKUP_NOT_CONFIGURED" -> R.string.offers_refused_unconfigured
    "MATCH_REQUEST_NOT_DISCOVERABLE" -> R.string.offers_refused_undiscoverable
    "OFFER_CANCEL_FORBIDDEN", "OFFER_DECISION_FORBIDDEN", "PICKUP_FORBIDDEN", "MATCH_REQUEST_FORBIDDEN",
    "PICKUP_NOT_FOR_OFFERS", "MATCH_NOT_FOR_OFFERS", "FORBIDDEN" -> R.string.offers_refused_forbidden
    else -> memberFailureText(code)
}
