package org.example.patchwork.shell.links

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import org.example.patchwork.shell.BuildConfig

/** The screen something outside the app asked for. [path] is a link's; [notification] is the ID of a tapped notification. */
data class Arrival(val path: String? = null, val notification: String? = null, val did: String? = null) {
    val target: LinkTarget? get() = path?.let(::notificationTarget)

    /**
     * What [member] may be led to. [did] is whose arrival this is, so a group link or a notification of one
     * member never opens for the next one who signs in on the phone.
     */
    fun targetFor(member: String?): LinkTarget? =
        target?.takeIf { it is LinkTarget.Listing || it is LinkTarget.Request || did == null || did == member }

    companion object {
        val Saver = listSaver<Arrival?, String>({ listOf(it?.path.orEmpty(), it?.notification.orEmpty(), it?.did.orEmpty()) }, {
            val (path, notification, did) = it.map { part -> part.ifEmpty { null } }
            if (path == null && notification == null) null else Arrival(path, notification, did)
        })
    }
}

/** Keeps the last arrival until the shell takes it, also while the activity starts over. */
class Arrivals : ViewModel() {
    var next by mutableStateOf<Arrival?>(null)

    /**
     * Reads what opened the app. Only the IDs in it are used: a notification names no screen, and a link opens
     * nothing but [publicTarget]. Another page of the website goes on to the browser.
     */
    fun take(context: Context, intent: Intent, member: String?, notificationOwner: () -> String?) {
        // From the list of recent apps this is an old link, not a new tap.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val notification = intent.getStringExtra(NOTIFICATION_ID)
        if (notification != null) {
            if (isId(notification)) next = Arrival(notification = notification, did = notificationOwner() ?: member)
            return
        }
        val path = pathOn(BuildConfig.WEB_ORIGIN, intent.dataString ?: return) ?: return
        if (publicTarget(path) == null) openWebsite(context, BuildConfig.WEB_ORIGIN, path)
        else next = Arrival(path, did = member)
    }
}

/** The name of the notification's ID in the message Patchwork sends. */
const val NOTIFICATION_ID = "notificationId"
