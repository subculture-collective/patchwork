package org.example.patchwork.shell.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.member.MemberApi
import org.example.patchwork.shell.member.MemberFailure
import org.json.JSONObject

data class PreferencesState(val values: PreferenceValues? = null, val busy: Boolean = false,
    val failure: String? = null, val saved: Boolean = false)

/**
 * Belongs to the signed-in member: signing out cancels [scope], so a late answer changes nothing.
 * [applyLanguage] switches the app once the account has the new language.
 */
class PreferencesModel(
    private val api: MemberApi,
    private val applyLanguage: (String) -> Unit,
    scope: CoroutineScope = MainScope(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel(scope) {
    var state by mutableStateOf(PreferencesState())
        private set
    private var loaded: PreferenceValues? = null
    private var attempt: Pair<String, String>? = null

    init { load() }

    fun load() = run({ preferenceValues(loadPreferences(api)) }) { values ->
        loaded = values
        state = PreferencesState(values)
    }

    fun edit(values: PreferenceValues) {
        if (!state.busy) state = PreferencesState(values)
    }

    /** Saves the edits still on screen. The language is saved when it is chosen. */
    fun save() {
        val before = loaded ?: return
        val typed = state.values ?: return
        change(PreferenceChanges(
            audience = typed.audience.takeIf { it != before.audience },
            sharing = typed.sharing.takeIf { it != before.sharing },
            noPermanentAddress = typed.noPermanentAddress.takeIf { it != before.noPermanentAddress }))
    }

    fun chooseLanguage(language: String) = change(PreferenceChanges(language = language))

    private fun change(changes: PreferenceChanges) {
        if (state.busy) return
        val before = loaded ?: return
        val typed = state.values ?: return
        run({
            // Read again, so that a change made elsewhere to something not edited here survives.
            val body = JSONObject().put("preferences", changedPreferences(loadPreferences(api), changes))
            val text = body.toString()
            val key = attempt?.takeIf { it.first == text }?.second
                ?: UUID.randomUUID().toString().also { attempt = text to it }
            savePreferences(api, body, key)
        }) { server ->
            attempt = null
            loaded = server
            // Edits that were not part of this save stay on screen.
            state = PreferencesState(server.copy(
                audience = typed.audience.takeIf { changes.audience == null && it != before.audience } ?: server.audience,
                sharing = typed.sharing.takeIf { changes.sharing == null && it != before.sharing } ?: server.sharing,
                noPermanentAddress = typed.noPermanentAddress
                    .takeIf { changes.noPermanentAddress == null && it != before.noPermanentAddress }
                    ?: server.noPermanentAddress), saved = true)
            if (changes.language != null) applyLanguage(server.language)
        }
    }

    private fun <T> run(call: () -> T, done: (T) -> Unit) {
        state = state.copy(busy = true, failure = null, saved = false)
        viewModelScope.launch {
            try { done(withContext(io) { call() }) }
            catch (failure: MemberFailure) { state = state.copy(busy = false, failure = failure.code) }
        }
    }
}
