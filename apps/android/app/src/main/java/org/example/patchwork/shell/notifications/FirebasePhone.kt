package org.example.patchwork.shell.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.iid.FirebaseInstanceIdReceiver
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.TimeUnit
import org.example.patchwork.shell.BuildConfig
import org.example.patchwork.shell.MainActivity
import org.example.patchwork.shell.R
import org.example.patchwork.shell.links.NOTIFICATION_ID
import org.example.patchwork.shell.links.isId
import org.example.patchwork.shell.storage.ProtectedFile

private var shared: PushInstallation? = null

/** Sign-in, the screen and the message service use the same instance, so they agree on who owns this phone. */
@Synchronized fun pushInstallation(context: Context): PushInstallation = shared
    ?: PushInstallation(ProtectedFile(context.applicationContext, "push-installation-v1", 4 * 1024),
        FirebasePhone(context.applicationContext)).also { shared = it }

/** The only part of the app that calls Google. Nothing here runs until the member turns notifications on. */
private class FirebasePhone(private val context: Context) : PushPhone {
    private val manager = context.getSystemService(NotificationManager::class.java)

    override val obstacle get() = when {
        BuildConfig.FIREBASE_PROJECT_ID.isEmpty() -> PushObstacle.NOT_IN_BUILD
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS ->
            PushObstacle.NO_SERVICES
        else -> null
    }

    override val allowed: Boolean get() {
        createChannel(context)
        return (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(channelId(context))?.importance != NotificationManager.IMPORTANCE_NONE
    }

    // The server addresses phones by this token. Firebase now prefers its installation ID, which the server does not take.
    @Suppress("DEPRECATION")
    override fun token(): String {
        startFirebase(context)
        return Tasks.await(FirebaseMessaging.getInstance().token, 30, TimeUnit.SECONDS)
    }

    @Suppress("DEPRECATION")
    override fun deleteToken() {
        startFirebase(context)
        Tasks.await(FirebaseMessaging.getInstance().deleteToken(), 30, TimeUnit.SECONDS)
        // The ID Google gave this copy of the app goes too.
        Tasks.await(FirebaseInstallations.getInstance().delete(), 30, TimeUnit.SECONDS)
    }

    override fun listen(on: Boolean) = context.packageManager.setComponentEnabledSetting(
        ComponentName(context, FirebaseInstanceIdReceiver::class.java),
        if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP)

    override fun clearShown() = manager.cancelAll()
}

private fun startFirebase(context: Context) {
    if (FirebaseApp.getApps(context).isNotEmpty()) return
    check(BuildConfig.FIREBASE_PROJECT_ID.isNotEmpty()) { "This build has no Firebase settings" }
    FirebaseApp.initializeApp(context, FirebaseOptions.Builder().setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
        .setApplicationId(BuildConfig.FIREBASE_APPLICATION_ID).setApiKey(BuildConfig.FIREBASE_API_KEY)
        .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build())
}

private fun channelId(context: Context) = context.getString(R.string.notifications_channel_id)

private fun createChannel(context: Context) = context.getSystemService(NotificationManager::class.java)
    .createNotificationChannel(NotificationChannel(channelId(context),
        context.getString(R.string.notifications_channel), NotificationManager.IMPORTANCE_DEFAULT))

/** What Google Play services hands to the app. While the app is not open, the library shows the server's general text itself. */
class PushMessages : FirebaseMessagingService() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.FIREBASE_PROJECT_ID.isNotEmpty()) startFirebase(this)
    }

    @Deprecated("The replacement needs Firebase installation IDs, which the server does not take")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) = pushInstallation(this).renewed()

    /** The app is open. It shows its own general sentence; the message's text and any link in it are not used. */
    override fun onMessageReceived(message: RemoteMessage) {
        val id = message.data[NOTIFICATION_ID]?.takeIf(::isId) ?: return
        if (!pushInstallation(this).arrived()) return
        createChannel(this)
        val open = PendingIntent.getActivity(this, id.hashCode(),
            Intent(this, MainActivity::class.java).putExtra(NOTIFICATION_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        getSystemService(NotificationManager::class.java).notify(id, 0,
            NotificationCompat.Builder(this, channelId(this)).setSmallIcon(R.drawable.notification)
                .setContentTitle(getString(R.string.app_title)).setContentText(getString(R.string.notifications_new))
                .setContentIntent(open).setAutoCancel(true).build())
    }
}
