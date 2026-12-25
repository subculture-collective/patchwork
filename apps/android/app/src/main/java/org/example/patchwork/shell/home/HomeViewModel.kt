package org.example.patchwork.shell.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.PublicDiscoveryRepository

/**
 * Loading until there are [listings] or a [failure] code. [zip] is the area they are for, empty for
 * the preview area. [unknownZip] is about the last ZIP entered, which changes nothing else.
 */
data class HomeState(val zip: String = "", val listings: NearbyListings? = null, val failure: String? = null,
    val unknownZip: Boolean = false)

/** The ZIP is kept in memory only, as the directory keeps its search. The functions it is given block. */
class HomeViewModel(
    private val repository: () -> PublicDiscoveryRepository,
    private val knows: (String) -> Boolean,
    scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val givingEnabled: () -> Boolean = { true },
) : ViewModel(scope) {
    var state by mutableStateOf(HomeState())
        private set
    /** True only while the server says that it takes no gifts. */
    var givingOff by mutableStateOf(false)
        private set
    private var generation = 0
    private var givingCheck: Job? = null

    fun refresh() {
        load(state.zip)
        givingCheck?.cancel()
        // When it cannot be checked, the link to give stays.
        givingCheck = viewModelScope.launch {
            givingOff = withContext(io) { runCatching { !givingEnabled() }.getOrDefault(false) }
        }
    }

    fun find(typed: String) {
        val zip = typed.trim()
        viewModelScope.launch {
            if (withContext(io) { runCatching { knows(zip) }.getOrDefault(false) }) load(zip)
            else state = state.copy(unknownZip = true)
        }
    }

    private fun load(zip: String) {
        val ticket = ++generation
        state = HomeState(zip)
        viewModelScope.launch {
            val result = withContext(io) { runCatching { repository().nearby(zip) } }
            if (ticket != generation) return@launch
            state = result.fold({ HomeState(zip, it) }, {
                HomeState(zip, failure = (it as? DiscoveryFailure)?.code ?: "REQUEST_FAILED")
            })
        }
    }
}
