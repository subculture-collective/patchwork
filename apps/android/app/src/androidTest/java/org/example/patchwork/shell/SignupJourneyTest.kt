package org.example.patchwork.shell

import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillTree
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.example.patchwork.shell.auth.*
import org.example.patchwork.shell.signup.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

private const val PASSWORD = "canary-password-7"
private const val EMAIL = "canary-email@example.test"
private const val INVITE = "canary-invite-abcde"
private const val HANDLE = "maple-street.subcult.tv"

private fun SemanticsNodeInteractionsProvider.show(tag: String) = onNodeWithTag(tag).performScrollTo().assertIsDisplayed()

private fun SemanticsNodeInteractionsProvider.fillSignup(passwordOnly: Boolean = false) {
    show("signup.password").performTextReplacement(PASSWORD)
    show("signup.repeat").performTextReplacement(PASSWORD)
    if (passwordOnly) return
    show("signup.handle").performTextReplacement("Maple-Street")
    show("signup.email").performTextReplacement(EMAIL)
    show("signup.invite").performTextReplacement(INVITE)
    show("signup.policies").performClick()
    show("signup.adult").performClick()
}

/** The whole journey against a scripted server and browser sign-in. */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class SignupJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var auth by mutableStateOf(AuthState())
    private val signup = Signup()
    private val sent = mutableListOf<SignupRequest>()
    private val signIns = mutableListOf<String>()
    private val copied = mutableListOf<String>()

    private fun show(tag: String) = compose.show(tag)
    private fun text(id: Int, vararg values: Any) = compose.activity.getString(id, *values)
    private fun editable(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun answer(result: SignupResult) {
        compose.runOnIdle { signup.finish(sent.last().handle, result) }
        compose.waitForIdle()
    }

    private fun render(language: String = "en", scale: Float = 1f, tree: AutofillTree? = null) = compose.setContent {
        val configuration = Configuration(LocalConfiguration.current).apply {
            setLocales(LocaleList.forLanguageTags(language)); fontScale = scale
        }
        CompositionLocalProvider(
            LocalContext provides LocalContext.current.createConfigurationContext(configuration),
            LocalConfiguration provides configuration,
            LocalDensity provides Density(LocalDensity.current.density, scale),
            LocalAutofillTree provides (tree ?: LocalAutofillTree.current),
            LocalClipboardManager provides object : ClipboardManager {
                override fun getText(): AnnotatedString? = null
                override fun setText(annotatedString: AnnotatedString) { copied += annotatedString.text }
            }
        ) {
            MaterialTheme {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SignupArea(signup, auth, false, { signup.prepare()?.let { sent += it } },
                        { signIns += it; auth = AuthState(AuthPhase.BROWSER) }) { signedOut ->
                        AuthPanel(auth, false, {}, { auth = AuthState(code = "SIGN_IN_CANCELLED") }, { _, _ -> }, {}, {}, signedOut)
                    }
                }
            }
        }
    }

    @Test fun createdAccountSurvivesAnInterruptedSignInWithoutBeingCreatedAgain() {
        render()
        compose.onNodeWithTag("auth.start").assertExists()
        show("signup.open").performClick()
        compose.onNodeWithTag("signup.submit").assertIsNotEnabled()
        compose.fillSignup()
        show("signup.submit").assertIsEnabled().performClick()
        compose.onNodeWithTag("signup.submit").assertIsNotEnabled()
        assertEquals(HANDLE, sent.single().handle)
        assertEquals(PASSWORD, sent.single().password)
        assertEquals("", editable("signup.password"))
        answer(SignupResult.Created)
        assertEquals("the browser sign-in starts by itself", listOf(HANDLE), signIns)
        compose.onNodeWithTag("signup.account").assertTextEquals(text(R.string.signup_created, HANDLE))
        show("auth.cancel").performClick()
        // Interrupted: the handle stays, and only sign-in is offered.
        compose.onNodeWithTag("auth.message").assertTextEquals(text(R.string.auth_cancelled))
        compose.onNodeWithTag("signup.account").assertTextEquals(text(R.string.signup_created, HANDLE))
        show("signup.unfinished")
        for (tag in listOf("signup.open", "signup.again", "signup.submit")) compose.onNodeWithTag(tag).assertDoesNotExist()
        show("signup.continue").performClick()
        assertEquals(listOf(HANDLE, HANDLE), signIns)
        assertEquals(1, sent.size)
        val policy = PolicyStatus(POLICY_VERSION, POLICY_DOCUMENTS, true)
        compose.runOnIdle { auth = AuthState(AuthPhase.CONSENT, "did:plc:fixture", policy) }
        compose.onNodeWithTag("auth.accept").assertExists()
        compose.onNodeWithTag("signup.account").assertDoesNotExist()
        compose.runOnIdle { auth = AuthState(AuthPhase.READY, "did:plc:fixture", policy) }
        compose.onNodeWithTag("signup.open").assertDoesNotExist()
        compose.runOnIdle { auth = AuthState() }
        compose.onNodeWithTag("signup.account").assertDoesNotExist()
        show("signup.open")
    }

    @Test fun lostAnswerIsPlainAndTheNextRefusalMayMeanTheAccountIsYours() {
        render()
        show("signup.open").performClick()
        compose.fillSignup()
        show("signup.submit").performClick()
        answer(SignupResult.Unknown)
        assertEquals(1, sent.size)
        assertTrue(signIns.isEmpty())
        show("signup.message").assertTextEquals(text(R.string.signup_lost))
        show("signup.uncertain").assertTextEquals(text(R.string.signup_uncertain, HANDLE))
        assertEquals(EMAIL, editable("signup.email"))
        compose.fillSignup(passwordOnly = true)
        show("signup.submit").performClick()
        answer(SignupResult.Refused("HANDLE_ALREADY_EXISTS"))
        assertEquals(2, sent.size)
        show("signup.message").assertTextEquals(text(R.string.signup_taken_maybe_yours))
        show("signup.signin").performClick()
        assertEquals(listOf(HANDLE), signIns)
        show("auth.cancel").performClick()
        compose.onNodeWithTag("signup.account").assertTextEquals(text(R.string.signup_uncertain, HANDLE))
        show("signup.again").performClick()
        show("signup.close").performClick()
        compose.onNodeWithTag("auth.start").assertExists()
    }

    @Test fun formIsProtectedFromScreenshotsKeyboardLearningAndTheClipboard() {
        val secure = { compose.runOnIdle { compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 } }
        render()
        assertFalse(secure())
        show("signup.open").performClick()
        assertTrue(secure())
        compose.fillSignup()
        assertNotEquals(PASSWORD, editable("signup.password"))
        val field = compose.onNodeWithTag("signup.password")
        assertTrue(SemanticsProperties.Password in field.fetchSemanticsNode().config)
        show("signup.reveal").assertTextEquals(text(R.string.signup_show)).performClick()
        show("signup.reveal").assertTextEquals(text(R.string.signup_hide))
        assertEquals(PASSWORD, editable("signup.password"))
        // Copying the visible password puts nothing on the clipboard.
        show("signup.password").performClick()
        field.performTextInputSelection(androidx.compose.ui.text.TextRange(0, PASSWORD.length))
        if (SemanticsActions.CopyText in field.fetchSemanticsNode().config) field.performSemanticsAction(SemanticsActions.CopyText)
        compose.runOnIdle { assertTrue(copied.isEmpty()) }
        for (tag in listOf("signup.handle", "signup.email", "signup.password", "signup.invite")) {
            show(tag).performClick()
            compose.waitUntil(5_000) {
                compose.runOnUiThread {
                    val info = EditorInfo()
                    compose.activity.currentFocus?.onCreateInputConnection(info) != null &&
                        info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
                }
            }
        }
        show("signup.close").performClick()
        assertFalse(secure())
        assertEquals(SignupForm(), signup.form)
    }

    @Test fun passwordManagersCanFillTheForm() {
        val tree = AutofillTree()
        render(tree = tree)
        show("signup.open").performClick()
        val values = mapOf(AutofillType.NewUsername to HANDLE, AutofillType.EmailAddress to EMAIL, AutofillType.NewPassword to PASSWORD)
        compose.runOnIdle {
            assertEquals(4, tree.children.size)
            tree.children.values.toList().forEach { tree.performAutofill(it.id, values.getValue(it.autofillTypes.single())) }
            assertEquals("maple-street", signup.form.label)
            assertEquals(EMAIL, signup.form.email)
            assertEquals(PASSWORD, signup.form.password)
            assertEquals(PASSWORD, signup.form.repeat)
        }
        show("signup.close").performClick()
        compose.runOnIdle { assertTrue(tree.children.isEmpty()) }
    }

    @Test fun spanishFitsANarrowPhoneWithLargeText() {
        render("es", 2f)
        show("signup.open").assertTextEquals("Crear cuenta").performClick()
        compose.fillSignup()
        for (tag in listOf("signup.reveal", "signup.terms", "signup.privacy", "signup.community-guidelines", "signup.close")) show(tag)
        show("signup.submit").assertTextEquals("Crear cuenta").performClick()
        answer(SignupResult.Unknown)
        show("signup.message").assertTextEquals("No llegó una respuesta clara, así que tu cuenta puede existir o no. No se volvió a enviar nada.")
        show("signup.signin").performClick()
        show("auth.cancel").performClick()
        for (tag in listOf("signup.account", "signup.unfinished", "signup.continue", "signup.again", "signup.other")) show(tag)
    }
}

/** The installed app itself, whose debug API address has nothing listening in this test. */
class SignupPrivacyTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun nothingTypedReachesSavedStateFilesOrLogs() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.onNodeWithTag("tab.account").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("signup.open").fetchSemanticsNodes().isNotEmpty() }
        compose.show("signup.open").performClick()
        compose.fillSignup()
        val state = Bundle()
        instrumentation.runOnMainSync { instrumentation.callActivityOnSaveInstanceState(compose.activity, state) }
        val parcel = Parcel.obtain()
        val saved = try { parcel.writeBundle(state); parcel.marshall() } finally { parcel.recycle() }
        assertClean("saved state", saved)
        // Saving outside a real stop leaves the activity paused for Compose, so start it again as a rotation does.
        compose.activityRule.scenario.recreate()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("signup.submit").fetchSemanticsNodes().isNotEmpty() }
        compose.show("signup.submit").performClick()
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("signup.message").fetchSemanticsNodes().isNotEmpty() }
        // Browsing still works, and leaving the form drops the passwords.
        compose.fillSignup(passwordOnly = true)
        compose.onNodeWithTag("tab.browse").performClick()
        compose.onNodeWithTag("signup.submit").assertDoesNotExist()
        compose.onNodeWithTag("tab.account").performClick()
        compose.show("signup.submit").assertIsNotEnabled()
        assertEquals("", compose.onNodeWithTag("signup.password").fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text)
        compose.activity.dataDir.walkTopDown().filter { it.isFile && it.canRead() }.forEach { assertClean(it.path, it.readBytes()) }
        val log = instrumentation.uiAutomation.executeShellCommand("logcat -d --pid=${android.os.Process.myPid()}")
        assertClean("log", ParcelFileDescriptor.AutoCloseInputStream(log).use { it.readBytes() })
    }

    private fun assertClean(where: String, bytes: ByteArray) {
        // Saved state holds UTF-16 text, files and logs UTF-8.
        val content = bytes.toString(Charsets.ISO_8859_1)
        for (canary in listOf(PASSWORD, EMAIL, INVITE)) for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE)) {
            assertFalse("$where holds a private value", canary.toByteArray(charset).toString(Charsets.ISO_8859_1) in content)
        }
    }
}
