package org.example.patchwork.shell.signup

import java.io.File
import org.example.patchwork.shell.R
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class SignupTest {
    private val kept = mutableListOf<String?>()
    private val signup = Signup { kept += it }
    private val handle = "maple-street.subcult.tv"
    private val secret = "canary-password-7"

    private fun fill(target: Signup = signup) {
        target.open()
        target.edit { SignupForm("maple-street", " neighbor@example.test ", secret, secret, "example-test-abcde-fghij", true, true) }
    }
    private fun send(result: SignupResult) {
        fill()
        signup.finish(signup.prepare()!!.handle, result)
    }
    private fun assertNoPassword() {
        assertEquals("", signup.form.password)
        assertEquals("", signup.form.repeat)
    }

    @Test fun formAllowsOnlyWhatTheServerAccepts() {
        val good = SignupForm("maple-street", "neighbor@example.test", secret, secret, "code", true, true)
        assertTrue(good.complete)
        listOf<SignupForm.() -> SignupForm>({ copy(label = "ab") }, { copy(label = "-ab") }, { copy(label = "ab-") },
            { copy(label = "a".repeat(19)) }, { copy(email = "neighbor") }, { copy(email = "a b@example.test") },
            { copy(email = "a".repeat(250) + "@b.test") }, { copy(password = "short", repeat = "short") },
            { copy(password = "p".repeat(257), repeat = "p".repeat(257)) }, { copy(repeat = "different") },
            { copy(invite = " ") }, { copy(documents = false) }, { copy(adult = false) }
        ).forEachIndexed { index, change -> assertFalse("case $index", good.change().complete) }
        assertTrue(good.copy(label = "abc").complete)
        assertTrue(good.copy(label = "a".repeat(18)).complete)
        assertEquals("maple-street", handleLabel(" Maple_Street.!".replace("_", "-")))
        assertEquals("maple-street", handleLabel("maple-street.subcult.tv"))
        assertEquals(18, handleLabel("a".repeat(40)).length)
    }

    @Test fun onlyALinkIsReadAsAnInvitationToken() {
        val token = "i".repeat(43)
        for (link in listOf("https://patchwork.example.test/signup?invite=$token",
            " patchwork.example.test/signup?returnTo=%2Fmap&invite=$token#top ")) {
            assertEquals(token, Invite.parse(link)!!.token)
            assertNull(Invite.parse(link)!!.code)
        }
        for (code in listOf("example-test-abcde-fghij", token)) {
            assertEquals(code, Invite.parse(" $code ")!!.code)
            assertNull(Invite.parse(code)!!.token)
        }
        for (bad in listOf("", "  ", "https://patchwork.example.test/signup", "https://patchwork.example.test/signup?invite=short",
            "https://patchwork.example.test/signup?invite=${token}x", "c".repeat(129))) assertNull(bad, Invite.parse(bad))
    }

    @Test fun passwordIsClearedByEveryAttemptAndByLeaving() {
        fill()
        val request = signup.prepare()!!
        assertEquals(secret, request.password)
        assertEquals("neighbor@example.test", request.email)
        assertEquals(SignupStep.SENDING, signup.step)
        assertNoPassword()
        assertNull("a second tap sends nothing", signup.prepare())
        signup.finish(handle, SignupResult.Refused("RATE_LIMITED"))
        assertNoPassword()
        for (result in listOf(SignupResult.Unknown, SignupResult.Refused("OFFLINE"))) { send(result); assertNoPassword() }
        fill(); signup.edit { copy(repeat = "different") }
        assertNull(signup.prepare())
        assertEquals("INVALID_SIGNUP_INPUT", signup.code)
        assertNoPassword()
        fill(); signup.edit { copy(invite = "https://patchwork.example.test/signup?invite=short") }
        assertNull(signup.prepare())
        assertEquals("INVALID_SIGNUP_INVITATION", signup.code)
        assertNoPassword()
        fill(); signup.clearPasswords(); assertNoPassword()
        assertEquals("maple-street", signup.form.label)
        fill(); signup.close()
        assertEquals(SignupForm(), signup.form)
        send(SignupResult.Created)
        assertEquals(SignupForm(), signup.form)
    }

    @Test fun createdAccountCanOnlyContinueToSignIn() {
        send(SignupResult.Created)
        assertEquals(SignupStep.ACCOUNT, signup.step)
        assertTrue(signup.certain)
        assertEquals(listOf<String?>(handle), kept)
        assertEquals(handle, signup.takeSignIn())
        assertNull("sign-in starts by itself only once", signup.takeSignIn())
        // Sign-in failed or was interrupted: the handle stays, and creating it again is not possible.
        signup.tryAgain()
        signup.open()
        assertNull(signup.prepare())
        assertEquals(SignupStep.ACCOUNT, signup.step)
        assertEquals(handle, signup.handle)
        val restarted = Signup(kept.last())
        assertEquals(SignupStep.ACCOUNT, restarted.step)
        assertEquals(handle, restarted.handle)
        assertTrue(restarted.certain)
        assertNull(restarted.takeSignIn())
        signup.close()
        assertNull(kept.last())
        assertNull(signup.handle)
    }

    @Test fun lostAnswerOffersSignInOrANewAttemptAndExplainsTheNextRefusal() {
        send(SignupResult.Unknown)
        assertEquals(SignupStep.FORM, signup.step)
        assertEquals(ANSWER_LOST, signup.code)
        assertEquals(handle, signup.handle)
        assertFalse(signup.certain)
        assertNull("never signs in by itself", signup.takeSignIn())
        assertTrue("an unconfirmed handle is not stored", kept.isEmpty())
        signup.signInInstead()
        assertEquals(SignupStep.ACCOUNT, signup.step)
        signup.tryAgain()
        assertEquals(SignupStep.FORM, signup.step)
        assertEquals("neighbor@example.test", signup.form.email.trim())
        send(SignupResult.Refused("HANDLE_ALREADY_EXISTS"))
        assertEquals(handle, signup.handle)
        assertEquals(R.string.signup_taken_maybe_yours, signupMessage(signup.code!!, signup.handle, handle))
        assertEquals(R.string.signup_taken, signupMessage("HANDLE_ALREADY_EXISTS", signup.handle, "oak.subcult.tv"))
        assertEquals(R.string.signup_taken, signupMessage("HANDLE_ALREADY_EXISTS", null, handle))
        // The account server checks a code before the handle, so a used code can mean the same thing.
        assertEquals(R.string.signup_code_maybe_used, signupMessage("INVALID_INVITE_CODE", signup.handle, handle))
        assertEquals(R.string.signup_invalid_code, signupMessage("INVALID_INVITE_CODE", null, handle))
    }

    @Test fun everyServerErrorHasItsOwnTextAndUnknownCodesAGeneralOne() {
        val errors = JSONArray(File(System.getProperty("patchwork.contracts"), "signup-errors.json").readText())
        assertTrue(errors.length() >= 20)
        for (index in 0 until errors.length()) errors.getJSONObject(index).let {
            val text = signupMessage(it.getString("code"), null, handle)
            assertNotEquals(it.getString("code"), R.string.signup_failed, text)
            assertEquals(it.getString("code"), it.getBoolean("accountMayExist"), text == R.string.signup_lost)
        }
        assertEquals(R.string.signup_failed, signupMessage("A_FUTURE_CODE", null, handle))
    }

    @Test fun nothingPrintsWhatWasTyped() {
        fill()
        val form = signup.form.toString()
        val request = signup.prepare()!!
        for (text in listOf(form, request.toString(), request.invite.toString())) {
            for (private in listOf(secret, "neighbor", "abcde")) assertFalse(text, private in text)
        }
    }
}
