package com.kintsugirun

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

enum class PermissionAction {
    REQUEST_RUNTIME,
    OPEN_SETTINGS
}

object PermissionStatusHelper {
    const val PREFS_NAME = AutoBackupManager.PREFS_NAME
    const val KEY_REQUESTED_NOTIFICATIONS = "key_requested_notifications"
    const val KEY_REQUESTED_LOCATION = "key_requested_location"

    private fun prefs(context: Context, preferences: SharedPreferences?): SharedPreferences {
        return preferences ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun areNotificationsEnabled(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        val systemEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (!systemEnabled) return false
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun hasFineLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun decideNotificationAction(
        sdkInt: Int,
        hasRequestedBefore: Boolean,
        shouldShowRationale: Boolean
    ): PermissionAction {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) {
            return PermissionAction.OPEN_SETTINGS
        }
        return if (hasRequestedBefore && !shouldShowRationale) {
            PermissionAction.OPEN_SETTINGS
        } else {
            PermissionAction.REQUEST_RUNTIME
        }
    }

    fun decideLocationAction(
        hasRequestedBefore: Boolean,
        shouldShowRationale: Boolean
    ): PermissionAction {
        return if (hasRequestedBefore && !shouldShowRationale) {
            PermissionAction.OPEN_SETTINGS
        } else {
            PermissionAction.REQUEST_RUNTIME
        }
    }

    fun hasRequestedNotifications(
        context: Context,
        preferences: SharedPreferences? = null
    ): Boolean {
        return prefs(context, preferences).getBoolean(KEY_REQUESTED_NOTIFICATIONS, false)
    }

    fun markNotificationsRequested(
        context: Context,
        preferences: SharedPreferences? = null
    ) {
        prefs(context, preferences).edit()
            .putBoolean(KEY_REQUESTED_NOTIFICATIONS, true)
            .apply()
    }

    fun hasRequestedLocation(
        context: Context,
        preferences: SharedPreferences? = null
    ): Boolean {
        return prefs(context, preferences).getBoolean(KEY_REQUESTED_LOCATION, false)
    }

    fun markLocationRequested(
        context: Context,
        preferences: SharedPreferences? = null
    ) {
        prefs(context, preferences).edit()
            .putBoolean(KEY_REQUESTED_LOCATION, true)
            .apply()
    }

    fun buildNotificationSettingsIntent(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Intent {
        if (sdkInt >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            if (intent.resolveActivity(context.packageManager) != null) {
                return intent
            }
        }
        return buildAppDetailsSettingsIntent(context)
    }

    fun buildAppDetailsSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
    }

    fun openSettingsSafely(context: Context, intent: Intent) {
        try {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
            } else {
                context.startActivity(buildAppDetailsSettingsIntent(context))
            }
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(buildAppDetailsSettingsIntent(context))
            } catch (_: Exception) {
                // No settings activity available on device.
            }
        }
    }
}
