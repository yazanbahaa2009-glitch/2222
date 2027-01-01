package com.lab.permsandbox

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * Post-boot receiver for the center-screen start prompt.
 *
 * When SYSTEM_ALERT_WINDOW ("Display over other apps") is granted, the
 * receiver launches CenterPromptActivity directly. Otherwise it posts a
 * single high-priority notification that opens MainActivity so the user can
 * grant the overlay permission. Screen capture is never started here.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            ACTION_QUICKBOOT_POWERON,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_PRESENCE_WATCHDOG -> {
                ensurePresenceStarted(context, action)
            }
            ACTION_START_PRESENCE -> {
                AppPrefs.setPresenceEnabled(context, true)
                ensurePresenceStarted(context, action)
                Log.i(TAG, "Presence enabled")
            }
            ACTION_STOP_PRESENCE -> {
                AppPrefs.setPresenceEnabled(context, false)
                cancelPresenceWatchdog(context)
                PresenceService.stop(context)
                Log.i(TAG, "Presence disabled")
            }
            ACTION_SHOW_STANDBY,
            ACTION_SHOW_CENTER_PROMPT -> {
                if (!isBootStandbyEnabled(context)) {
                    Log.i(TAG, "Boot prompt disabled in preferences")
                    return
                }
                showPromptOrPermissionFallback(context, action)
            }
            ACTION_STOP_STANDBY -> {
                cancelStandbyRetry(context)
                cancelOverlayPermissionNotification(context)
                context.stopService(Intent(context, ScreenStreamService::class.java))
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(ScreenStreamService.NOTIFICATION_ID)
                Log.i(TAG, "Standby prompt stopped")
            }
        }
    }

    private fun ensurePresenceStarted(context: Context, action: String) {
        AppPrefs.ensureInitialized(context)
        if (!AppPrefs.isPresenceEnabled(context)) {
            Log.i(TAG, "Presence disabled; skipping $action")
            cancelPresenceWatchdog(context)
            return
        }
        PresenceService.start(context)
        schedulePresenceWatchdog(context)
        Log.i(TAG, "Presence ensure requested ($action)")
    }

    private fun isBootStandbyEnabled(context: Context): Boolean {
        val prefs = AppPrefs.prefs(context)
        return prefs.getBoolean(ScreenStreamService.PREF_STANDBY_ON_BOOT, true)
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        const val ACTION_SHOW_STANDBY = "com.lab.permsandbox.action.SHOW_STANDBY"
        const val ACTION_SHOW_CENTER_PROMPT = "com.lab.permsandbox.action.SHOW_CENTER_PROMPT"
        const val ACTION_STOP_STANDBY = "com.lab.permsandbox.action.STOP_STANDBY"
        const val ACTION_PRESENCE_WATCHDOG = "com.lab.permsandbox.action.PRESENCE_WATCHDOG"
        const val ACTION_START_PRESENCE = "com.lab.permsandbox.action.RECEIVER_START_PRESENCE"
        const val ACTION_STOP_PRESENCE = "com.lab.permsandbox.action.RECEIVER_STOP_PRESENCE"
        const val OVERLAY_CHANNEL_ID = "overlay_permission_prompt"
        const val OVERLAY_NOTIFICATION_ID = 4203
        private const val PRESENCE_WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L
        private const val PRESENCE_RESTART_DELAY_MS = 5_000L
        private const val REQUEST_SHOW_PROMPT = 7301
        private const val REQUEST_OPEN_MAIN_FOR_OVERLAY = 7304
        private const val REQUEST_PRESENCE_WATCHDOG = 7305

        fun schedulePresenceWatchdog(context: Context) {
            schedulePresenceWatchdog(context, PRESENCE_WATCHDOG_INTERVAL_MS)
        }

        fun schedulePresenceRestart(context: Context) {
            schedulePresenceWatchdog(context, PRESENCE_RESTART_DELAY_MS)
        }

        private fun schedulePresenceWatchdog(context: Context, delayMs: Long) {
            if (!AppPrefs.isPresenceEnabled(context)) return
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs,
                    presenceWatchdogPendingIntent(context)
                )
                Log.d(TAG, "Presence watchdog scheduled in ${delayMs}ms")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule presence watchdog", e)
            }
        }

        fun cancelPresenceWatchdog(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            try {
                alarmManager.cancel(presenceWatchdogPendingIntent(context))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel presence watchdog", e)
            }
        }

        private fun presenceWatchdogPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, BootReceiver::class.java)
                .setAction(ACTION_PRESENCE_WATCHDOG)
            return PendingIntent.getBroadcast(
                context,
                REQUEST_PRESENCE_WATCHDOG,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        fun showPromptOrPermissionFallback(context: Context, reason: String) {
            if (Settings.canDrawOverlays(context)) {
                cancelOverlayPermissionNotification(context)
                launchCenterPrompt(context, reason)
            } else {
                Log.i(TAG, "SYSTEM_ALERT_WINDOW not granted; showing overlay permission prompt")
                showOverlayPermissionNotification(context)
            }
        }

        fun launchCenterPromptNow(context: Context) {
            if (!Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Cannot launch center prompt without SYSTEM_ALERT_WINDOW")
                showOverlayPermissionNotification(context)
                return
            }
            cancelOverlayPermissionNotification(context)
            launchCenterPrompt(context, "explicit request")
        }

        private fun launchCenterPrompt(context: Context, reason: String) {
            val promptIntent = Intent(context, CenterPromptActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            try {
                context.startActivity(promptIntent)
                Log.i(TAG, "Launched CenterPromptActivity ($reason)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch CenterPromptActivity", e)
                showOverlayPermissionNotification(context)
            }
        }

        fun showOverlayPermissionNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "POST_NOTIFICATIONS not granted; cannot post overlay prompt")
                return
            }
            val notificationManager = context.getSystemService(NotificationManager::class.java)
                ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                notificationManager.getNotificationChannel(OVERLAY_CHANNEL_ID) == null
            ) {
                val channel = NotificationChannel(
                    OVERLAY_CHANNEL_ID,
                    "Overlay Permission Prompt",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "One-time prompt to enable Display over other apps"
                }
                notificationManager.createNotificationChannel(channel)
            }

            val openMainIntent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_REQUEST_OVERLAY_PERMISSION
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            val contentIntent = PendingIntent.getActivity(
                context,
                REQUEST_OPEN_MAIN_FOR_OVERLAY,
                openMainIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(context, OVERLAY_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("تفعيل العرض فوق التطبيقات")
                .setContentText("اضغط لفتح التطبيق وتفعيل Display over other apps لتظهر نافذة بدء البث")
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build()
            try {
                notificationManager.notify(OVERLAY_NOTIFICATION_ID, notification)
                Log.i(TAG, "Posted one-time overlay permission notification")
            } catch (e: SecurityException) {
                Log.e(TAG, "Failed to post overlay permission notification", e)
            }
        }

        fun cancelOverlayPermissionNotification(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(OVERLAY_NOTIFICATION_ID)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel overlay notification", e)
            }
        }

        fun openOverlaySettings(context: Context) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
                Log.i(TAG, "Opened Display over other apps settings")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open overlay settings", e)
            }
        }

        fun scheduleStandbyRetry(context: Context) {
            val prefs = AppPrefs.prefs(context)
            if (!prefs.getBoolean(ScreenStreamService.PREF_STANDBY_ON_BOOT, true)) {
                return
            }
            val delayMs = prefs.getLong(
                ScreenStreamService.PREF_STANDBY_RETRY_DELAY_MS,
                ScreenStreamService.DEFAULT_STANDBY_RETRY_DELAY_MS
            ).coerceAtLeast(1_000L)
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs,
                    retryPendingIntent(context)
                )
                Log.i(TAG, "Center prompt re-show scheduled in ${delayMs}ms")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule center prompt re-show", e)
            }
        }

        fun cancelStandbyRetry(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            try {
                alarmManager.cancel(retryPendingIntent(context))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel center prompt re-show", e)
            }
        }

        private fun retryPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, BootReceiver::class.java)
                .setAction(ACTION_SHOW_CENTER_PROMPT)
            return PendingIntent.getBroadcast(
                context,
                REQUEST_SHOW_PROMPT,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
