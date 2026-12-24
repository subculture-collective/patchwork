package org.example.patchwork.shell.listing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.discovery.DiscoveryFailure
import org.example.patchwork.shell.discovery.PublicApi
import org.example.patchwork.shell.discovery.PublicCard

/** Which listing to open. [summary] is the list's card for it, when there was one, and [searchedZip] the search's ZIP. */
data class ListingTarget(val uri: String, val dataset: String, val summary: PublicCard? = null, val searchedZip: String = "")

/** Loading until there is a [listing] or a [failure] code. */
data class ListingState(val target: ListingTarget, val listing: Listing? = null, val failure: String? = null)

class ListingViewModel : ViewModel() {
    private val api by lazy { PublicApi(BuildConfig.API_BASE_URL) }
    var state by mutableStateOf<ListingState?>(null)
        private set
    private var generation = 0

    /** Always reads the listing again. */
    fun open(target: ListingTarget) {
        val ticket = ++generation
        state = ListingState(target)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { api.listing(target.uri, target.dataset) } }
            if (ticket != generation) return@launch
            state = result.fold({ ListingState(target, listing = it) }, {
                ListingState(target, failure = (it as? DiscoveryFailure)?.code ?: "REQUEST_FAILED")
            })
        }
    }

    fun close() { ++generation; state = null }
}
