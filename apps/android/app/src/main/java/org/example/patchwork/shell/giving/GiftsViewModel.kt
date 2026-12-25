package org.example.patchwork.shell.giving

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.R
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

@StringRes
fun giftsFailureText(code: String): Int = when (code) {
    // A server without payment settings answers this to every giving request.
    "PAYMENTS_UNAVAILABLE" -> R.string.giving_unavailable
    else -> memberFailureText(code).let { if (it == R.string.member_failed) R.string.giving_load_failed else it }
}

/** A status of a gift made once. One this version does not know is never shown as one it knows. */
@StringRes
fun giftStatusText(status: String): Int = when (status) {
    "pending" -> R.string.giving_status_pending
    "succeeded" -> R.string.giving_status_succeeded
    "failed" -> R.string.giving_status_failed
    "refunded" -> R.string.giving_status_refunded
    "disputed" -> R.string.giving_status_disputed
    else -> R.string.giving_status_unknown
}

@StringRes
fun monthlyStatusText(status: String): Int = when (status) {
    "incomplete" -> R.string.giving_status_incomplete
    "incomplete_expired" -> R.string.giving_status_incomplete_expired
    "trialing" -> R.string.giving_status_trialing
    "active" -> R.string.giving_status_active
    "past_due" -> R.string.giving_status_past_due
    "canceled" -> R.string.giving_status_canceled
    "unpaid" -> R.string.giving_status_unpaid
    "paused" -> R.string.giving_status_paused
    else -> R.string.giving_status_unknown
}

/** The line about [gift]'s period, or null when it has none to come or its status says nothing about one. */
@StringRes
fun periodText(gift: MonthlyGift): Int? = when {
    gift.periodEnd == null -> null
    monthlyStatusText(gift.status).let {
        it == R.string.giving_status_canceled || it == R.string.giving_status_incomplete_expired ||
            it == R.string.giving_status_unknown
    } -> null
    gift.endsThen -> R.string.giving_ends
    else -> R.string.giving_renews
}

/** [history] is null until an answer, and again after a read that failed. */
class GiftsState(val history: GiftHistory? = null, val busy: Boolean = false, @StringRes val failure: Int? = null)

/** It lives with the signed-in member and nothing in it is written to the phone. */
class GiftsViewModel(
    private val api: GivingApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope) {
    var state by mutableStateOf(GiftsState())
        private set

    fun load() {
        if (state.busy) return
        state = GiftsState(state.history, busy = true)
        viewModelScope.launch {
            state = try {
                GiftsState(withContext(io) { api.history() })
            } catch (failure: MemberFailure) {
                GiftsState(failure = giftsFailureText(failure.code))
            }
        }
    }
}
