package org.example.patchwork.shell.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Opens the phone's settings page for this app. It takes nothing, so that a screen which holds something private can
 * use it without a way to pass that on: only the app's own package name leaves.
 */
internal fun Activity.openAppSettings() {
    try {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    } catch (_: ActivityNotFoundException) {} // The text beside the button says where to find it.
}
