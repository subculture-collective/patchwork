package org.example.patchwork.shell.signup

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.text.InputType
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import java.net.URI
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.R
import org.example.patchwork.shell.auth.AuthPhase
import org.example.patchwork.shell.auth.AuthState
import org.example.patchwork.shell.ui.CheckRow

/**
 * Account creation around the sign-in panel, for signed-out people only. [signIn] draws that
 * panel, with the given content in place of its handle field when there is any.
 */
@Composable
fun SignupArea(signup: Signup, auth: AuthState, busy: Boolean, onSubmit: () -> Unit, onSignIn: (String) -> Unit,
    signIn: @Composable (signedOut: (@Composable () -> Unit)?) -> Unit) {
    val waiting = auth.phase == AuthPhase.SIGNED_OUT || auth.phase == AuthPhase.BROWSER
    LaunchedEffect(waiting) { if (!waiting) signup.close() }
    LaunchedEffect(signup.signInDue) { signup.takeSignIn()?.let(onSignIn) }
    if (auth.phase == AuthPhase.SIGNED_OUT && (signup.step == SignupStep.FORM || signup.step == SignupStep.SENDING)) {
        SignupFormPanel(signup, onSubmit, onSignIn)
        return
    }
    val handle = signup.handle
    if (!waiting || signup.step != SignupStep.ACCOUNT || handle == null) {
        signIn(null)
        if (auth.phase == AuthPhase.SIGNED_OUT && !busy) {
            Text(stringResource(R.string.signup_new))
            OutlinedButton(onClick = signup::open, modifier = Modifier.testTag("signup.open")) { Text(stringResource(R.string.signup_create)) }
        }
        return
    }
    Text(stringResource(if (signup.certain) R.string.signup_created else R.string.signup_uncertain, handle),
        Modifier.testTag("signup.account").semantics { liveRegion = LiveRegionMode.Polite })
    signIn {
        if (!signup.signInDue) {
            Text(stringResource(if (signup.certain) R.string.signup_unfinished else R.string.signup_uncertain_help),
                Modifier.testTag("signup.unfinished"))
            Button(onClick = { onSignIn(handle) }, modifier = Modifier.testTag("signup.continue")) {
                Text(stringResource(R.string.signup_continue))
            }
            if (!signup.certain) TextButton(onClick = signup::tryAgain, modifier = Modifier.testTag("signup.again")) {
                Text(stringResource(R.string.signup_again))
            }
            TextButton(onClick = signup::close, modifier = Modifier.testTag("signup.other")) {
                Text(stringResource(R.string.signup_other))
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SignupFormPanel(signup: Signup, onSubmit: () -> Unit, onSignIn: (String) -> Unit) {
    val form = signup.form
    val enabled = signup.step == SignupStep.FORM
    // Hidden at first and again after every attempt.
    var shown by remember(enabled) { mutableStateOf(false) }
    ProtectForm(signup)
    // Back closes the form, except while an answer is on its way.
    BackHandler { if (enabled) signup.close() }
    Text(stringResource(R.string.signup_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.signup_ownership))
    PrivateInput {
        Field(form.label, R.string.signup_handle, "signup.handle", enabled, KeyboardType.Ascii,
            hint = if (form.labelValid) stringResource(R.string.signup_handle_full, form.label + HANDLE_SUFFIX)
                else stringResource(R.string.signup_handle_help, HANDLE_SUFFIX),
            fill = AutofillType.NewUsername) { signup.edit { copy(label = handleLabel(it)) } }
        Field(form.email, R.string.signup_email, "signup.email", enabled, KeyboardType.Email,
            hint = stringResource(R.string.signup_recovery), fill = AutofillType.EmailAddress) { signup.edit { copy(email = it) } }
        // The keyboard's copy command works even on hidden text, so nothing here may reach the clipboard.
        val clipboard = LocalClipboardManager.current
        CompositionLocalProvider(LocalClipboardManager provides remember(clipboard) { PasteOnly(clipboard) }) {
            Field(form.password, R.string.signup_password, "signup.password", enabled, KeyboardType.Password, hidden = !shown,
                hint = stringResource(R.string.signup_password_help),
                fill = AutofillType.NewPassword) { signup.edit { copy(password = it) } }
            Field(form.repeat, R.string.signup_repeat, "signup.repeat", enabled, KeyboardType.Password, hidden = !shown,
                hint = if (form.repeat.isNotEmpty() && form.repeat != form.password) stringResource(R.string.signup_mismatch) else null,
                fill = AutofillType.NewPassword) { signup.edit { copy(repeat = it) } }
        }
        TextButton(onClick = { shown = !shown }, enabled = enabled, modifier = Modifier.testTag("signup.reveal")) {
            Text(stringResource(if (shown) R.string.signup_hide else R.string.signup_show))
        }
        Field(form.invite, R.string.signup_invite, "signup.invite", enabled, KeyboardType.Uri,
            hint = stringResource(if (Invite.parse(form.invite)?.token != null) R.string.signup_invite_ready
                else R.string.signup_invite_help)) { signup.edit { copy(invite = it) } }
    }
    CheckRow(stringResource(R.string.signup_policies, POLICY_VERSION), form.documents, "signup.policies", enabled) {
        signup.edit { copy(documents = it) }
    }
    val links = LocalUriHandler.current
    listOf(R.string.consent_terms to "terms", R.string.consent_privacy to "privacy",
        R.string.consent_guidelines to "community-guidelines").forEach { (label, page) ->
        // The web app serves the policy pages on the API's own origin.
        TextButton(onClick = { runCatching { links.openUri(URI(BuildConfig.API_BASE_URL).resolve("/legal/$page").toString()) } },
            modifier = Modifier.testTag("signup.$page")) { Text(stringResource(R.string.signup_read, stringResource(label))) }
    }
    CheckRow(stringResource(R.string.consent_age), form.adult, "signup.adult", enabled) { signup.edit { copy(adult = it) } }

    val handle = signup.handle
    signup.code?.let { code ->
        Text(stringResource(signupMessage(code, handle, form.label + HANDLE_SUFFIX)), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("signup.message").semantics { liveRegion = LiveRegionMode.Assertive })
    }
    if (enabled && handle != null) {
        Text(stringResource(R.string.signup_uncertain, handle), Modifier.testTag("signup.uncertain"))
        Button(onClick = { signup.signInInstead(); onSignIn(handle) }, modifier = Modifier.testTag("signup.signin")) {
            Text(stringResource(R.string.signup_sign_in_as, handle))
        }
    }
    if (enabled && !form.complete) Text(stringResource(R.string.signup_incomplete))
    Button(onClick = onSubmit, enabled = enabled && form.complete, modifier = Modifier.testTag("signup.submit")) {
        Text(stringResource(if (!enabled) R.string.signup_sending else if (handle != null) R.string.signup_again else R.string.signup_create))
    }
    TextButton(onClick = signup::close, enabled = enabled, modifier = Modifier.testTag("signup.close")) {
        Text(stringResource(R.string.signup_close))
    }
}

/** [unanswered] is a handle whose creation got no answer; a refusal afterwards may be about that very account. */
@StringRes
fun signupMessage(code: String, unanswered: String?, handle: String): Int = when (code) {
    ANSWER_LOST, "PDS_UNAVAILABLE", "INTERNAL_ERROR" -> R.string.signup_lost
    "OFFLINE" -> R.string.signup_offline
    "INVALID_SIGNUP_INPUT" -> R.string.signup_invalid
    "INVALID_HANDLE" -> R.string.signup_invalid_handle
    "RESERVED_HANDLE" -> R.string.signup_reserved
    "HANDLE_ALREADY_EXISTS" -> if (unanswered == handle) R.string.signup_taken_maybe_yours else R.string.signup_taken
    "INVALID_INVITE_CODE" -> if (unanswered != null) R.string.signup_code_maybe_used else R.string.signup_invalid_code
    "INVALID_SIGNUP_INVITATION" -> R.string.signup_invalid_link
    "INVALID_PASSWORD" -> R.string.signup_invalid_password
    "RATE_LIMITED", "PDS_RATE_LIMITED" -> R.string.signup_rate_limited
    "SIGNUP_INVITATIONS_UNAVAILABLE", "PDS_INVITE_ISSUANCE_UNAVAILABLE" -> R.string.signup_links_unavailable
    "INVALID_POLICY_CONSENT" -> R.string.signup_policy_changed
    "PDS_SIGNUP_FAILED" -> R.string.signup_refused
    "CSRF_ORIGIN_INVALID", "UNSUPPORTED_MEDIA_TYPE", "REQUEST_BODY_TOO_LARGE", "MALFORMED_JSON", "INVALID_REQUEST",
    "INSECURE_API" -> R.string.signup_unsupported
    else -> R.string.signup_failed
}

private fun Context.activity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/** While the form is open: no screenshots or recent-apps preview. When it goes: no passwords, except across a rotation. */
@Composable
private fun ProtectForm(signup: Signup) {
    val view = LocalView.current
    DisposableEffect(view, signup) {
        val activity = view.context.activity()
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (activity?.isChangingConfigurations != true) signup.clearPasswords()
        }
    }
}

private class PasteOnly(private val real: ClipboardManager) : ClipboardManager {
    override fun getText() = real.getText()
    override fun hasText() = real.hasText()
    override fun setText(annotatedString: AnnotatedString) = Unit
}

/** Asks the keyboard not to learn from, suggest or correct anything typed inside. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PrivateInput(content: @Composable () -> Unit) {
    val interceptor = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod(PlatformTextInputMethodRequest { info ->
                request.createInputConnection(info).also {
                    info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    info.inputType = info.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
            })
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Field(value: String, @StringRes label: Int, tag: String, enabled: Boolean, keyboard: KeyboardType,
    hidden: Boolean = false, hint: String? = null, fill: AutofillType? = null, onChange: (String) -> Unit) {
    val change by rememberUpdatedState(onChange)
    val autofill = LocalAutofill.current
    val tree = LocalAutofillTree.current
    val node = remember(fill) { fill?.let { AutofillNode(listOf(it), onFill = { text -> change(text) }) } }
    DisposableEffect(tree, node) {
        if (node != null) tree += node
        onDispose { if (node != null) tree.children.remove(node.id) }
    }
    OutlinedTextField(value, onChange, enabled = enabled, singleLine = true, label = { Text(stringResource(label)) },
        supportingText = hint?.let { { Text(it) } },
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .onGloballyPositioned { node?.boundingBox = it.boundsInWindow() }
            .onFocusChanged { focus ->
                if (node?.boundingBox != null) {
                    if (focus.isFocused) autofill?.requestAutofillForNode(node) else autofill?.cancelAutofillForNode(node)
                }
            })
}
