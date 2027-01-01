package com.lab.permsandbox

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Notification-free presence coordinator using intermittent HTTPS beacons with
 * random jitter (45-130s). It is driven by AlarmManager + PresenceBeaconReceiver
 * instead of a foreground service, so standby never shows a presence notification.
 */
object PresenceService {
    const val TAG = "PresenceService"
    const val ACTION_BEACON = "com.lab.permsandbox.action.PRESENCE_BEACON"
    const val ACTION_START = "com.lab.permsandbox.action.START_PRESENCE"
    const val ACTION_STOP = "com.lab.permsandbox.action.STOP_PRESENCE"
    const val EXTRA_REASON = "presence_reason"

    private const val REQUEST_BEACON = 7401
    private const val LEGACY_CHANNEL_ID = "presence_service"
    private const val LEGACY_NOTIFICATION_ID = 4204
    private const val PENDING_PROMPT_PREF = "presence_pending_prompt_locked"
    private const val BEACON_CONNECT_TIMEOUT_SECONDS = 4L
    private const val BEACON_WRITE_TIMEOUT_SECONDS = 4L
    private const val BEACON_READ_TIMEOUT_SECONDS = 6L
    private const val BEACON_CALL_TIMEOUT_SECONDS = 8L
    private const val WAKE_LOCK_TIMEOUT_MS = 12_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val beaconInFlight = AtomicBoolean(false)
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(BEACON_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(BEACON_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(BEACON_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(BEACON_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start(context: Context) {
        val appContext = context.applicationContext
        if (!AppPrefs.isPresenceEnabled(appContext)) return
        isRunning = true
        cleanupLegacyNotification(appContext)
        BootReceiver.schedulePresenceWatchdog(appContext)
        scheduleNextBeacon(appContext, "presence start")
        triggerBeaconNow(appContext, "presence start")
    }

    fun stop(context: Context) {
        val appContext = context.applicationContext
        isRunning = false
        cancelBeaconAlarm(appContext)
        activeCall?.cancel()
        activeCall = null
        beaconInFlight.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        AppPrefs.prefs(appContext).edit().putBoolean(PENDING_PROMPT_PREF, false).apply()
    }

    private fun cleanupLegacyNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.cancel(LEGACY_NOTIFICATION_ID)
            manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clean up legacy presence notification", e)
        }
    }

    private fun triggerBeaconNow(context: Context, reason: String) {
        val intent = Intent(context, PresenceBeaconReceiver::class.java)
            .setAction(ACTION_BEACON)
            .putExtra(EXTRA_REASON, reason)
        try {
            context.sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to trigger immediate presence beacon", e)
        }
    }

    internal fun executeBeacon(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult?,
        reason: String
    ) {
        val appContext = context.applicationContext
        if (!AppPrefs.isPresenceEnabled(appContext)) {
            finishPending(pendingResult)
            return
        }
        isRunning = true
        deliverDeferredPromptIfPossible(appContext)

        if (!beaconInFlight.compareAndSet(false, true)) {
            Log.d(TAG, "Presence beacon already in flight; skipping ($reason)")
            finishPending(pendingResult)
            return
        }

        val wakeLock = acquireWakeLock(appContext)
        if (!isNetworkAvailable(appContext) && !isLocalSignalingUrl(appContext)) {
            Log.i(TAG, "Network unavailable; deferring presence beacon ($reason)")
            beaconInFlight.set(false)
            scheduleNextBeacon(appContext, "no network")
            releaseBeaconResources(pendingResult, wakeLock)
            return
        }

        val rawUrl = AppPrefs.signalingUrl(appContext)
        val beaconUrl = buildBeaconUrl(rawUrl)
        if (beaconUrl == null) {
            Log.e(TAG, "Invalid signaling URL for presence beacon: $rawUrl")
            beaconInFlight.set(false)
            scheduleNextBeacon(appContext, "invalid beacon URL")
            releaseBeaconResources(pendingResult, wakeLock)
            return
        }

        val sessionId = AppPrefs.sessionId(appContext)
        val deviceName = AppPrefs.deviceName(appContext)
        val beaconState = if (ScreenStreamService.isStreaming) "streaming" else "standby"
        val payload = JSONObject()
            .put("sessionId", sessionId)
            .put("deviceName", deviceName)
            .put("state", beaconState)
            .put("appVersion", appVersionName(appContext))
            .put("roomId", AppPrefs.roomId(appContext))

        val request = Request.Builder()
            .url(beaconUrl)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        val call = okHttpClient.newCall(request)
        activeCall = call
        Log.i(
            TAG,
            "Sending presence beacon ($reason) session=$sessionId " +
                "state=$beaconState url=$beaconUrl"
        )

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (activeCall === call) activeCall = null
                mainHandler.post {
                    Log.w(TAG, "Presence beacon failed: ${e.message}", e)
                    beaconInFlight.set(false)
                    scheduleNextBeacon(appContext, "failure")
                    releaseBeaconResources(pendingResult, wakeLock)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (activeCall === call) activeCall = null
                val code = response.code
                val bodyText = try {
                    response.use { it.body?.string().orEmpty() }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read presence beacon response", e)
                    ""
                }
                mainHandler.post {
                    if (code !in 200..299) {
                        Log.w(TAG, "Presence beacon HTTP $code body=$bodyText")
                    } else {
                        Log.i(TAG, "Presence beacon accepted HTTP $code")
                        handleBeaconResponse(appContext, bodyText)
                    }
                    beaconInFlight.set(false)
                    scheduleNextBeacon(appContext, "response")
                    releaseBeaconResources(pendingResult, wakeLock)
                }
            }
        })
    }

    private fun releaseBeaconResources(
        pendingResult: BroadcastReceiver.PendingResult?,
        wakeLock: PowerManager.WakeLock?
    ) {
        try {
            if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release beacon wake lock", e)
        }
        finishPending(pendingResult)
    }

    private fun finishPending(pendingResult: BroadcastReceiver.PendingResult?) {
        if (pendingResult == null) return
        try {
            pendingResult.finish()
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock(context: Context): PowerManager.WakeLock? {
        val powerManager = context.getSystemService(PowerManager::class.java) ?: return null
        return try {
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "${context.packageName}:presence-beacon"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire beacon wake lock", e)
            null
        }
    }

    private fun handleBeaconResponse(context: Context, bodyText: String) {
        if (bodyText.isBlank()) return
        val response = try {
            JSONObject(bodyText)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed beacon response", e)
            return
        }

        val command = when {
            !response.isNull("pendingCommand") &&
                response.optString("pendingCommand").isNotBlank() ->
                response.optString("pendingCommand")
            !response.isNull("command") &&
                response.optString("command").isNotBlank() ->
                response.optString("command")
            else -> ""
        }
        if (command != "prompt_start") return

        val requestedSessionId = response.optString("sessionId").trim()
        val currentSessionId = AppPrefs.sessionId(context)
        if (requestedSessionId.isNotEmpty() &&
            currentSessionId.isNotEmpty() &&
            requestedSessionId != currentSessionId
        ) {
            Log.w(
                TAG,
                "Ignoring prompt_start for session=$requestedSessionId current=$currentSessionId"
            )
            return
        }
        if (ScreenStreamService.isStreaming) {
            Log.i(
                TAG,
                "Ignoring prompt_start because stream is active session=$currentSessionId"
            )
            AppPrefs.prefs(context).edit().putBoolean(PENDING_PROMPT_PREF, false).apply()
            return
        }
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == false) {
            AppPrefs.prefs(context).edit().putBoolean(PENDING_PROMPT_PREF, true).apply()
            Log.i(
                TAG,
                "Device locked; deferring prompt_start until unlock session=$currentSessionId"
            )
            return
        }
        Log.i(TAG, "Received prompt_start via presence beacon session=$currentSessionId")
        BootReceiver.showPromptOrPermissionFallback(context, "presence_beacon_prompt")
    }

    private fun deliverDeferredPromptIfPossible(context: Context) {
        val prefs = AppPrefs.prefs(context)
        if (!prefs.getBoolean(PENDING_PROMPT_PREF, false)) return
        val userManager = context.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == false) return
        prefs.edit().putBoolean(PENDING_PROMPT_PREF, false).apply()
        if (ScreenStreamService.isStreaming) {
            Log.i(TAG, "Discarding deferred prompt_start because stream is active")
        } else {
            Log.i(TAG, "Delivering deferred prompt_start after unlock")
            BootReceiver.showPromptOrPermissionFallback(
                context,
                "deferred_presence_prompt"
            )
        }
    }

    private fun scheduleNextBeacon(context: Context, reason: String) {
        if (!AppPrefs.isPresenceEnabled(context)) return
        val delayMs = Random.nextLong(45_000L, 130_001L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        if (alarmManager == null) {
            Log.e(TAG, "AlarmManager unavailable; cannot schedule next presence beacon")
            return
        }
        try {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAt,
                beaconPendingIntent(context)
            )
            Log.i(TAG, "Next presence beacon in ${delayMs}ms (${delayMs / 1000}s): $reason")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule next presence beacon", e)
        }
    }

    private fun cancelBeaconAlarm(context: Context) {
        try {
            context.getSystemService(AlarmManager::class.java)
                ?.cancel(beaconPendingIntent(context))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel presence beacon alarm", e)
        }
    }

    private fun beaconPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, PresenceBeaconReceiver::class.java)
            .setAction(ACTION_BEACON)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_BEACON,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isLocalSignalingUrl(context: Context): Boolean {
        val raw = AppPrefs.signalingUrl(context)
        val normalized = when {
            raw.startsWith("ws://", ignoreCase = true) ->
                "http://" + raw.substring("ws://".length)
            raw.startsWith("wss://", ignoreCase = true) ->
                "https://" + raw.substring("wss://".length)
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw
            else -> return isLocalAddress(raw)
        }
        val host = normalized.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "10.0.2.2" ||
            host.endsWith(".local")
    }

    private fun buildBeaconUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val normalized = when {
            trimmed.startsWith("ws://", ignoreCase = true) ->
                "http://" + trimmed.substring("ws://".length)
            trimmed.startsWith("wss://", ignoreCase = true) ->
                "https://" + trimmed.substring("wss://".length)
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> {
                val defaultScheme = if (isLocalAddress(trimmed)) "http://" else "https://"
                defaultScheme + trimmed
            }
        }
        val base = normalized.toHttpUrlOrNull() ?: return null
        if (base.scheme != "http" && base.scheme != "https") return null
        val builder = base.newBuilder()
        builder.encodedPath("/api/presence/beacon")
        builder.query(null)
        builder.fragment(null)
        return builder.build().toString()
    }

    private fun appVersionName(context: Context): String = try {
        val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.versionName?.takeIf { it.isNotBlank() } ?: "1.0"
    } catch (e: Exception) {
        "1.0"
    }

    private fun isLocalAddress(value: String): Boolean {
        val authority = value.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = if (authority.startsWith("[")) {
            authority.substringAfter("[").substringBefore("]")
        } else {
            authority.substringBefore(":")
        }.lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host.endsWith(".local")) return true
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 127 ||
            parts[0] == 10 ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31)
    }
}

/**
 * Alarm/broadcast entry point for notification-free presence beaconing.
 */
class PresenceBeaconReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != PresenceService.ACTION_BEACON) return
        val reason = intent.getStringExtra(PresenceService.EXTRA_REASON) ?: "alarm"
        PresenceService.executeBeacon(
            context.applicationContext,
            goAsync(),
            reason
        )
    }
}
