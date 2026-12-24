package org.example.patchwork.shell.moderation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.member.MemberFailure

enum class PauseCommand { PAUSE, RESUME }

/** What became of the last command. The state of the service itself is only ever [PauseState.service]. */
enum class PauseNotice { SENT, UNCLEAR, SIGN_IN_TOO_OLD, OVERRIDE, REFUSED, NO_SCREEN_LOCK, NOT_UNLOCKED }

/** [service] is null until the server has been read, and again while a command makes the last reading worthless. */
data class PauseState(val loading: Boolean = false, val service: Maintenance? = null, val failure: String? = null,
    val reasons: Set<PauseReason> = emptySet(), val message: String? = null, val asking: PauseCommand? = null,
    val working: Boolean = false, val notice: PauseNotice? = null, val refusal: String? = null) {
    override fun toString() = "PauseState(redacted)"
}

/** The server wants a sign-in from the last five minutes. Null when the app does not know when that was. */
fun signInExpiry(signedInAt: Instant?): Instant? = signedInAt?.plus(Duration.ofMinutes(5))

/** Pausing and resuming all of Patchwork. It shares the unlock and the scope of the [ModerationViewModel]. */
class PauseModel(private val api: ModerationApi, private val scope: CoroutineScope, private val io: CoroutineDispatcher,
    private val gate: UnlockGate, private val denied: () -> Unit) {
    var state by mutableStateOf(PauseState())
        private set
    private var generation = 0

    fun load() {
        if (state.working) return
        val own = ++generation
        state = state.copy(loading = true, service = null, failure = null)
        scope.launch {
            val answer = runCatching { withContext(io) { api.maintenance() } }
            if (own != generation) return@launch
            val failure = answer.exceptionOrNull()
            if ((failure as? MemberFailure)?.status == 403) return@launch denied()
            state = state.copy(loading = false, service = answer.getOrNull(), failure = failure?.code())
        }
    }

    fun choose(reason: PauseReason, chosen: Boolean) {
        if (!state.working) state = state.copy(reasons = if (chosen) state.reasons + reason else state.reasons - reason)
    }

    fun edit(message: String) { if (!state.working) state = state.copy(message = message) }

    /** [message] is what the person saw in the field, which starts with a suggestion. */
    fun ask(command: PauseCommand, message: String = "") {
        val service = state.service ?: return
        if (state.working || service.override || service.active == (command == PauseCommand.PAUSE)) return
        if (command == PauseCommand.PAUSE) {
            if (state.reasons.isEmpty() || message.trim().length !in 1..PUBLIC_MESSAGE_MAX) return
            state = state.copy(message = message)
        }
        state = state.copy(asking = command, notice = null, refusal = null)
    }

    /** Closes the question. A command that has left cannot be taken back this way. */
    fun cancel() {
        if (state.working) return
        gate.cancel()
        state = state.copy(asking = null)
    }

    fun confirm(lock: DeviceLock) {
        val command = state.asking ?: return
        if (state.working) return
        gate.pass(lock, { problem ->
            state = state.copy(asking = null, notice = if (problem == UnlockProblem.NO_SCREEN_LOCK) PauseNotice.NO_SCREEN_LOCK else PauseNotice.NOT_UNLOCKED)
        }) { send(command) }
    }

    private fun send(command: PauseCommand) {
        val own = ++generation
        val reasons = state.reasons
        val message = state.message.orEmpty().trim()
        state = state.copy(working = true)
        scope.launch {
            val failure = runCatching {
                withContext(io) { if (command == PauseCommand.PAUSE) api.pause(reasons, message) else api.resume() }
            }.exceptionOrNull()
            if (own != generation) return@launch
            val status = (failure as? MemberFailure)?.status ?: 0
            if (status == 403) return@launch denied()
            state = state.copy(working = false, asking = null, refusal = failure?.code(), notice = when {
                failure == null -> PauseNotice.SENT
                failure.code() == PAUSE_STEP_UP -> PauseNotice.SIGN_IN_TOO_OLD
                failure.code() == PAUSE_OVERRIDE -> PauseNotice.OVERRIDE
                failure.unclear() -> PauseNotice.UNCLEAR
                else -> PauseNotice.REFUSED
            })
            if (failure == null) state = state.copy(reasons = emptySet(), message = null)
            // Whatever the answer was, only a new reading says where the service stands.
            load()
        }
    }

    fun clear() {
        generation++
        state = PauseState()
    }
}

internal fun Throwable.code() = (this as? MemberFailure)?.code ?: "REQUEST_FAILED"

/** True when the server may have done it all the same. */
internal fun Throwable.unclear(): Boolean =
    this !is MemberFailure || status == 0 || status >= 500 || status in 200..299 || code.startsWith("IDEMPOTENCY")
