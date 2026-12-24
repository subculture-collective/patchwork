package org.example.patchwork.shell.signup

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.patchwork.shell.BuildConfig

/** Saved state holds one value: the handle of a created account that has not signed in yet. */
class SignupViewModel(saved: SavedStateHandle) : ViewModel() {
    private val api: SignupApi = SignupHttpApi(BuildConfig.API_BASE_URL)
    val signup = Signup(saved["signup.created"]) { saved["signup.created"] = it }

    fun submit() {
        val request = signup.prepare() ?: return
        viewModelScope.launch { signup.finish(request.handle, withContext(Dispatchers.IO) { api.create(request) }) }
    }

    override fun onCleared() {
        api.cancel()
        signup.close()
    }
}
