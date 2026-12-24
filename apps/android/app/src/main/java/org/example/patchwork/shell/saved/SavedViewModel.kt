package org.example.patchwork.shell.saved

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
import org.example.patchwork.shell.discovery.PublicGeography
import org.example.patchwork.shell.member.MemberFailure
import org.example.patchwork.shell.member.memberFailureText

/** Plain-language text for a refused save, change or removal. */
@StringRes
fun savedFailureText(code: String): Int = when (code) {
    "SAVED_LIMIT" -> R.string.saved_limit
    "RESOURCE_NOT_FOUND" -> R.string.saved_resource_gone
    "SAVED_ITEM_NOT_FOUND" -> R.string.saved_item_gone
    "INVALID_POSTAL_CODE" -> R.string.saved_invalid_zip
    "INVALID_SAVED_DISCOVERY" -> R.string.saved_invalid
    else -> memberFailureText(code)
}

data class SavedState(
    /** Null until the first answer. */
    val items: List<SavedItem>? = null,
    val busy: Boolean = false,
    @StringRes val loadFailure: Int? = null,
    @StringRes val notice: Int? = null,
    val openId: String? = null,
    /** Counts openings, so each one runs the saved search afresh. */
    val opens: Int = 0
) {
    /** The item on screen. One that was removed cannot be. */
    val open: SavedItem? get() = items?.find { it.id == openId && it.canOpen }
}

interface SavedActions {
    fun reload()
    fun open(id: String)
    fun close()
    fun setAlerts(id: String, enabled: Boolean)
    fun remove(id: String)
}

/** The member's lists. It lives with the signed-in member and nothing in it is written to the phone. */
class SavedViewModel(
    private val api: SavedApi,
    private val geography: () -> PublicGeography,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ViewModel(scope), SavedActions {
    var state by mutableStateOf(SavedState())
        private set

    // One key for each change until it succeeds. The change itself is in the name.
    private val keys = mutableMapOf<String, String>()

    override fun reload() {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch { refresh() }
    }

    override fun open(id: String) { state = state.copy(openId = id, opens = state.opens + 1, notice = null) }
    override fun close() { state = state.copy(openId = null) }

    override fun setAlerts(id: String, enabled: Boolean) = change("alerts:$id:$enabled") { api.setAlerts(id, enabled, it) }
    override fun remove(id: String) = change("remove:$id") { api.remove(id, it) }

    /** What the server says afterwards is what the screen shows, whether or not the change went through. */
    private fun change(name: String, effect: (String) -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, notice = null)
        viewModelScope.launch {
            val key = keys.getOrPut(name) { UUID.randomUUID().toString() }
            try {
                withContext(io) { effect(key) }
                keys.remove(name)
            } catch (failure: MemberFailure) {
                state = state.copy(notice = savedFailureText(failure.code))
            }
            refresh()
        }
    }

    private suspend fun refresh() {
        state = try {
            val items = withContext(io) { api.list(geography) }
            state.copy(items = items, busy = false, loadFailure = null)
        } catch (failure: MemberFailure) {
            state.copy(busy = false, loadFailure = savedFailureText(failure.code))
        }
    }
}
