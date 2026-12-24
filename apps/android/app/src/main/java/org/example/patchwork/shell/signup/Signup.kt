package org.example.patchwork.shell.signup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The accounts Patchwork creates all live on this server. */
const val HANDLE_SUFFIX = ".subcult.tv"

/** What this build asks people to accept. SignupHttpApiTest binds it to the server's current version. */
const val POLICY_VERSION = "2026-07-28"
val POLICY_DOCUMENTS = listOf("terms-of-use", "privacy-notice", "community-guidelines",
    "synthetic-data-disclosure", "location-sharing-consent")

/** An invitation as the server takes it: a typed code, or the token inside a shared link. */
class Invite private constructor(val code: String?, val token: String?) {
    override fun toString() = "Invite(redacted)"

    companion object {
        private val link = Regex("[?&]invite=([A-Za-z0-9_-]{43})(?:[&#]|$)")

        /** Only a link carries a token, so a code is never mistaken for one. Null when it is neither. */
        fun parse(text: String): Invite? {
            val value = text.trim()
            link.find(value)?.let { return Invite(null, it.groupValues[1]) }
            return if (value.isEmpty() || value.length > 128 || "://" in value || "invite=" in value) null
                else Invite(value, null)
        }
    }
}

/** What a person has typed. Memory only: nothing here may be saved, logged or restored. */
data class SignupForm(
    val label: String = "", val email: String = "", val password: String = "", val repeat: String = "",
    val invite: String = "", val documents: Boolean = false, val adult: Boolean = false
) {
    val labelValid get() = Regex("[a-z0-9][a-z0-9-]{1,16}[a-z0-9]").matches(label)
    val passwordValid get() = password.length in 8..256
    val complete get() = labelValid && email.trim().length <= 254 && Regex("[^\\s@]+@[^\\s@]+").matches(email.trim()) &&
        passwordValid && password == repeat && invite.isNotBlank() && documents && adult

    override fun toString() = "SignupForm(redacted)"
}

/** Keeps what the server allows, and drops the suffix when a password manager fills the full handle. */
fun handleLabel(text: String) = text.trim().lowercase(java.util.Locale.ROOT).removeSuffix(HANDLE_SUFFIX)
    .filter { it in 'a'..'z' || it in '0'..'9' || it == '-' }.take(18)

class SignupRequest(val handle: String, val email: String, val password: String, val invite: Invite) {
    override fun toString() = "SignupRequest(redacted)"
}

sealed interface SignupResult {
    data object Created : SignupResult
    /** The server or this app refused, so this attempt created nothing. */
    data class Refused(val code: String) : SignupResult
    /** The request went out and no reliable answer came back. The account may exist. */
    data object Unknown : SignupResult
}

interface SignupApi {
    /** Blocking. Sends at most once and never throws. */
    fun create(request: SignupRequest): SignupResult
    fun cancel()
}

/** ACCOUNT means only sign-in is left; [Signup.certain] says whether the account is known to exist. */
enum class SignupStep { CLOSED, FORM, SENDING, ACCOUNT }

const val ANSWER_LOST = "ANSWER_LOST"

/**
 * Creating an account, up to handing its handle to the browser sign-in. Use on the UI thread.
 * [keep] stores the handle of an account that was created but not signed in, and nothing else.
 */
class Signup(restored: String? = null, private val keep: (String?) -> Unit = {}) {
    var form by mutableStateOf(SignupForm())
        private set
    var step by mutableStateOf(if (restored == null) SignupStep.CLOSED else SignupStep.ACCOUNT)
        private set
    /** The created account's handle, or one whose creation got no answer. */
    var handle by mutableStateOf(restored)
        private set
    var certain by mutableStateOf(restored != null)
        private set
    var code by mutableStateOf<String?>(null)
        private set
    /** Sign-in has yet to be started for an account that was just created. */
    var signInDue by mutableStateOf(false)
        private set

    fun open() { if (step == SignupStep.CLOSED) step = SignupStep.FORM }

    fun edit(change: SignupForm.() -> SignupForm) { if (step == SignupStep.FORM) form = form.change() }

    fun clearPasswords() { form = form.copy(password = "", repeat = "") }

    /** The request to send, or null when something is still wrong. Either way the form drops the password. */
    fun prepare(): SignupRequest? {
        if (step != SignupStep.FORM) return null
        val filled = form
        clearPasswords()
        code = null
        val invite = Invite.parse(filled.invite)
        if (!filled.complete || invite == null) {
            code = if (filled.complete) "INVALID_SIGNUP_INVITATION" else "INVALID_SIGNUP_INPUT"
            return null
        }
        step = SignupStep.SENDING
        return SignupRequest(filled.label + HANDLE_SUFFIX, filled.email.trim(), filled.password, invite)
    }

    fun finish(sent: String, result: SignupResult) {
        if (step != SignupStep.SENDING) return
        when (result) {
            SignupResult.Created -> {
                form = SignupForm()
                handle = sent
                certain = true
                signInDue = true
                step = SignupStep.ACCOUNT
                keep(sent)
            }
            is SignupResult.Refused -> { code = result.code; step = SignupStep.FORM }
            SignupResult.Unknown -> { handle = sent; code = ANSWER_LOST; step = SignupStep.FORM }
        }
    }

    /** The handle to sign in with right after creation, once. */
    fun takeSignIn(): String? = handle.takeIf { signInDue }.also { signInDue = false }

    /** Leaves the form to sign in with a handle that may or may not exist. */
    fun signInInstead() {
        if (step != SignupStep.FORM || handle == null) return
        clearPasswords()
        step = SignupStep.ACCOUNT
    }

    /** Back to the form, but never for an account that is known to exist. */
    fun tryAgain() {
        if (step == SignupStep.ACCOUNT && !certain) { code = null; step = SignupStep.FORM }
    }

    /** Forgets everything: the person closed the form, signed in or left the app. */
    fun close() {
        form = SignupForm()
        handle = null
        certain = false
        code = null
        signInDue = false
        step = SignupStep.CLOSED
        keep(null)
    }
}
