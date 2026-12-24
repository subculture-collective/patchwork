package org.example.patchwork.shell.moderation

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import org.example.patchwork.shell.R

/** The phone's own unlock. Tests stand in for it. */
interface DeviceLock {
    /** False when the phone has no PIN, pattern or password. */
    val secure: Boolean
    /** Shows the phone's prompt and answers once, on the main thread. The result takes the prompt away. */
    fun ask(answer: (Boolean) -> Unit): () -> Unit
}

/** The platform's prompt: fingerprint or face, or else the screen lock. */
class PhoneLock(private val context: Context) : DeviceLock {
    override val secure get() = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    override fun ask(answer: (Boolean) -> Unit): () -> Unit {
        val prompt = BiometricPrompt.Builder(context).setTitle(context.getString(R.string.moderation_unlock_title))
            .setSubtitle(context.getString(R.string.moderation_unlock_help)).apply {
                if (Build.VERSION.SDK_INT >= 30) setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
                else @Suppress("DEPRECATION") setDeviceCredentialAllowed(true)
            }.build()
        val signal = CancellationSignal()
        // One finger that does not match is not an answer yet: the prompt stays and lets the person try again.
        prompt.authenticate(signal, context.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = answer(true)
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = answer(false)
        })
        return signal::cancel
    }
}

enum class UnlockProblem { NO_SCREEN_LOCK, NOT_UNLOCKED }

const val UNLOCK_WINDOW_MS = 5 * 60 * 1000L

/**
 * Asks for the phone's unlock when the last one was too long ago. It protects a phone that lies open. It is a check
 * in this app and tells the server nothing. [elapsed] must also count while the phone sleeps.
 */
class UnlockGate(private val elapsed: () -> Long = SystemClock::elapsedRealtime) {
    private var unlockedAt: Long? = null
    private var ticket = 0
    private var dismiss: () -> Unit = {}

    /** Runs [go] once the person at this phone is known, or [refused]. A later request or [cancel] ends this one. */
    fun pass(lock: DeviceLock, refused: (UnlockProblem) -> Unit, go: () -> Unit) {
        cancel()
        val own = ticket
        if (!lock.secure) return refused(UnlockProblem.NO_SCREEN_LOCK)
        val last = unlockedAt
        if (last != null && elapsed() - last <= UNLOCK_WINDOW_MS) return go()
        val close = lock.ask { unlocked ->
            // An answer for a screen, case or account that has gone does nothing, and does not count as an unlock.
            if (own == ticket) {
                ticket++
                dismiss = {}
                if (unlocked) { unlockedAt = elapsed(); go() } else refused(UnlockProblem.NOT_UNLOCKED)
            }
        }
        if (own == ticket) dismiss = close
    }

    fun cancel() {
        ticket++
        dismiss.also { dismiss = {} }()
    }
}
