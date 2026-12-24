package org.example.patchwork.shell.notifications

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

/** What this phone can say about notifications on it. */
enum class PhoneStatus {
    /** This build has no notification service, or the phone has no Google Play services. */
    NOT_IN_BUILD, NO_SERVICES,
    OFF, ON,
    /** On, but the server has not confirmed it since the app started. */
    UNCONFIRMED,
    /** On, but Patchwork does not send anything to phones yet. */
    NOT_SENT,
    /** On, but the phone's own settings hold notifications back. */
    HELD_BACK
}

/** What came of the phone's own question. */
enum class Permission { DENIED, BLOCKED }

data class ChannelsState(
    /** Null until the first answer. */
    val channels: Channels? = null,
    val phone: PhoneStatus? = null,
    val refused: Permission? = null,
    val email: String = "",
    val code: String = "",
    val busy: Boolean = false,
    @StringRes val failure: Int? = null,
    @StringRes val emailNotice: Int? = null,
    @StringRes val phoneNotice: Int? = null
) {
    // Addresses and codes must not reach a log through this object.
    override fun toString() = "ChannelsState(redacted)"
}

interface ChannelsActions {
    fun reload()
    fun editEmail(value: String)
    fun editCode(value: String)
    fun addEmail()
    fun confirmEmail()
    fun removeEmail()
    /** Turns notifications on when the phone already allows them. False when it first has to ask. */
    fun turnOn(): Boolean
    fun answered(granted: Boolean, canAskAgain: Boolean)
    fun turnOff()
    fun retry()
}

/** Where notifications go: email for the account, and this phone. What is typed is never saved. */
class ChannelsViewModel(
    private val api: NotificationsApi,
    private val did: String,
    private val phone: PushInstallation,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), ChannelsActions {
    var state by mutableStateOf(ChannelsState())
        private set
    private val keys = mutableMapOf<String, String>()

    override fun reload() = work { refresh() }

    /** Also when the person comes back from the phone's settings, where they may have changed something. */
    fun look() { state = state.copy(phone = status(), refused = state.refused.takeIf { !phone.allowed }) }

    override fun editEmail(value: String) { state = state.copy(email = value.take(320)) }
    override fun editCode(value: String) { state = state.copy(code = value.take(2000)) }

    override fun addEmail() {
        val address = state.email.trim()
        if (address.isEmpty()) return
        email("add:$address", R.string.notifications_email_sent, { api.addEmail(address, it) }) { api.choose("email", true) }
    }
    override fun confirmEmail() {
        val token = emailToken(state.code)
        if (token == null) state = state.copy(emailNotice = R.string.notifications_code_invalid)
        // Mail needs a confirmed address and the account's choice. The first try at the choice may have failed.
        else email("confirm:$token", R.string.notifications_email_confirmed, { api.confirmEmail(token, it) }) {
            api.choose("email", true)
        }
    }
    override fun removeEmail() = email("remove", R.string.notifications_email_removed, { api.removeEmail(it) }) {
        api.choose("email", false)
    }

    override fun turnOn(): Boolean {
        if (!phone.allowed) return false
        push { phone.turnOn(did, api); null }
        return true
    }
    /** The person has answered, or the phone did not ask because they said no for good earlier. */
    override fun answered(granted: Boolean, canAskAgain: Boolean) {
        if (granted && turnOn()) return
        state = state.copy(refused = if (canAskAgain) Permission.DENIED else Permission.BLOCKED, phoneNotice = null)
    }
    override fun turnOff() = push { phone.turnOff(did, api); R.string.notifications_phone_stopped }
    override fun retry() = push { phone.register(did, api); null }

    private fun email(name: String, @StringRes done: Int, request: (String) -> Unit, then: () -> Unit = {}) = work {
        val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
        val notice = try {
            withContext(io) { request(key) }
            keys.clear()
            state = state.copy(email = "", code = "")
            withContext(io) { then() }
            done
        } catch (failure: MemberFailure) { failureText(failure.code) }
        refresh()
        state = state.copy(emailNotice = notice)
    }

    private fun push(change: () -> Int?) = work {
        val notice = try { withContext(io) { change() } } catch (failure: MemberFailure) { failureText(failure.code) }
        refresh()
        state = state.copy(phoneNotice = notice, refused = null)
    }

    private suspend fun refresh() {
        state = state.copy(phone = status())
        state = state.copy(channels = withContext(io) { api.channels() })
    }

    private fun status(): PhoneStatus = when (phone.obstacle) {
        PushObstacle.NOT_IN_BUILD -> PhoneStatus.NOT_IN_BUILD
        PushObstacle.NO_SERVICES -> PhoneStatus.NO_SERVICES
        null -> when {
            phone.owner != did -> PhoneStatus.OFF
            !phone.allowed -> PhoneStatus.HELD_BACK
            phone.registered == null -> PhoneStatus.UNCONFIRMED
            phone.registered?.deliveryAvailable == false -> PhoneStatus.NOT_SENT
            else -> PhoneStatus.ON
        }
    }

    private fun work(block: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, failure = null, emailNotice = null, phoneNotice = null)
        viewModelScope.launch {
            try { block() } catch (failure: MemberFailure) { state = state.copy(failure = failureText(failure.code)) }
            state = state.copy(busy = false)
        }
    }

    @StringRes private fun failureText(code: String) = when (code) {
        "INVALID_NOTIFICATION_EMAIL" -> R.string.notifications_email_invalid
        "NOTIFICATION_EMAIL_ALREADY_REGISTERED" -> R.string.notifications_email_taken
        "EMAIL_DELIVERY_UNAVAILABLE" -> R.string.notifications_email_unavailable
        "EMAIL_VERIFICATION_DELIVERY_FAILED" -> R.string.notifications_email_not_sent
        "EMAIL_CONFIRMATION_INVALID" -> R.string.notifications_code_invalid
        "PUSH_OPT_IN_REQUIRED" -> R.string.notifications_phone_off_elsewhere
        PUSH_SERVICE_UNAVAILABLE -> R.string.notifications_phone_service
        else -> memberFailureText(code)
    }
}
