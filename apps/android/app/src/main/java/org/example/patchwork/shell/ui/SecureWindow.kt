package org.example.patchwork.shell.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

private val holders = WeakHashMap<Window, Int>()

internal fun Context.activity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/**
 * While this is on screen: no screenshots, and nothing in the recent-apps preview. Several parts
 * of one screen can ask, and the window stays protected until the last of them has gone.
 */
@Composable
internal fun SecureWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.activity()?.window
        if (window != null) {
            holders[window] = (holders[window] ?: 0) + 1
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (window != null) {
                val left = (holders[window] ?: 1) - 1
                holders[window] = left
                if (left == 0) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}
