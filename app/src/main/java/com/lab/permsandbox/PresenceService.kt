package com.lab.permsandbox

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import kotlin.random.Random

/**
 * Lightweight foreground presence service using intermittent HTTPS beacons
 * with random jitter (45-130s) instead of a permanent standby WebSocket.
 * A short-lived beacon is sent to /api/presence/beacon and the response may
 * carry a pending prompt_start command that opens the center prompt.
 */
class PresenceService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(BEACON_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(BEACON_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(BEACON_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(BEACON_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private var beaconCall: Call? = null
    private var beaconInFlight = false
    private var stopping = false
    private var foregroundStarted = false
    private var lastBeaconSucceeded: Boolean? = null
    private var lastBeaconAtMs = 0L

    @Volatile
    private var networkAvailable = true
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pendingPromptWhileLocked = false

    override fun onCreate() {
        super.onCreate()
        AppPrefs.ensureInitialized(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.i(TAG, "Presence stop requested")
            stopPresenceInternal()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!AppPrefs.isPresenceEnabled(this)) {
            Log.i(TAG, "Presence disabled in preferences; stopping")
            stopPresenceInternal()
            stopSelf()
            return START_NOT_STICKY
        }

        stopping = false
        startForegroundCompat()
        isRunning = true
        startNetworkMonitoring()
        deliverDeferredPromptIfPossible()
        BootReceiver.schedulePresenceWatchdog(this)

        when (action) {
            ACTION_BEACON -> sendBeacon("alarm")
            else -> sendBeacon(if (intent == null) "service restarted" else "start requested")
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (AppPrefs.isPresenceEnabled(this)) {
            BootReceiver.schedulePresenceWatchdog(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val wasStopping = stopping
        stopPresenceInternal(removeForeground = false)
        if (!wasStopping && AppPrefs.isPresenceEnabled(this)) {
            Log.i(TAG, "Presence service destroyed by system; scheduling restart")
            BootReceiver.schedulePresenceRestart(this)
        }
        super.onDestroy()
    }

    private fun deliverDeferredPromptIfPossible() {
        if (!pendingPromptWhileLocked) return
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == false) return
        pendingPromptWhileLocked = false
        if (ScreenStreamService.isStreaming) {
            Log.i(TAG, "Discarding deferred prompt_start because stream is active")
        } else {
            Log.i(TAG, "Delivering deferred prompt_start after unlock")
            BootReceiver.showPromptOrPermissionFallback(
                this,
                "deferred_presence_prompt"
            )
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Device Presence",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Sends periodic presence beacons to receive stream prompts"
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            ScreenStreamService.isStreaming -> "البث نشط"
            beaconInFlight -> "جارٍ إرسال نبض الحضور..."
            lastBeaconSucceeded == false ->
                "تعذر إرسال آخر نبض؛ ستتم إعادة المحاولة تلقائياً"
            lastBeaconSucceeded == true ->
                "نبض الحضور نشط (كل 45–130 ثانية)"
            else -> "نبض الحضور الدوري نشط"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("الحضور والاتصال")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update presence notification", e)
        }
    }

    private fun sendBeacon(reason: String) {
        if (stopping) return
        if (!AppPrefs.isPresenceEnabled(this)) {
            stopPresenceInternal()
            stopSelf()
            return
        }
        if (beaconInFlight) {
            Log.d(TAG, "Presence beacon already in flight; skipping ($reason)")
            return
        }
        if (!canAttemptConnection()) {
            Log.i(TAG, "Network unavailable; deferring presence beacon ($reason)")
            lastBeaconSucceeded = null
            updateNotification()
            scheduleNextBeacon("no network")
            return
        }

        val rawUrl = AppPrefs.signalingUrl(this)
        val beaconUrl = buildBeaconUrl(rawUrl)
        if (beaconUrl == null) {
            Log.e(TAG, "Invalid signaling URL for presence beacon: $rawUrl")
            lastBeaconSucceeded = false
            updateNotification()
            scheduleNextBeacon("invalid beacon URL")
            return
        }

        val sessionId = AppPrefs.sessionId(this)
        val deviceName = AppPrefs.deviceName(this)
        val beaconState = if (ScreenStreamService.isStreaming) "streaming" else "standby"
        val payload = JSONObject()
            .put("sessionId", sessionId)
            .put("deviceName", deviceName)
            .put("state", beaconState)
            .put("appVersion", appVersionName())
            .put("roomId", AppPrefs.roomId(this))

        val request = Request.Builder()
            .url(beaconUrl)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        val call = okHttpClient.newCall(request)
        beaconInFlight = true
        beaconCall = call
        updateNotification()
        Log.i(
            TAG,
            "Sending presence beacon ($reason) session=$sessionId " +
                "state=$beaconState url=$beaconUrl"
        )

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                mainHandler.post {
                    if (stopping || call !== beaconCall) return@post
                    beaconInFlight = false
                    beaconCall = null
                    lastBeaconSucceeded = false
                    Log.w(TAG, "Presence beacon failed: ${e.message}", e)
                    updateNotification()
                    scheduleNextBeacon("failure")
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val bodyText = try {
                    response.use { it.body?.string().orEmpty() }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read presence beacon response", e)
                    ""
                }
                mainHandler.post {
                    if (stopping || call !== beaconCall) return@post
                    beaconInFlight = false
                    beaconCall = null
                    if (code !in 200..299) {
                        lastBeaconSucceeded = false
                        Log.w(TAG, "Presence beacon HTTP $code body=$bodyText")
                    } else {
                        lastBeaconSucceeded = true
                        lastBeaconAtMs = System.currentTimeMillis()
                        Log.i(TAG, "Presence beacon accepted HTTP $code")
                        handleBeaconResponse(bodyText)
                    }
                    updateNotification()
                    scheduleNextBeacon("response")
                }
            }
        })
    }

    private fun handleBeaconResponse(bodyText: String) {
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
        val currentSessionId = AppPrefs.sessionId(this)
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
            pendingPromptWhileLocked = false
            return
        }
        val userManager = getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked == false) {
            pendingPromptWhileLocked = true
            Log.i(
                TAG,
                "Device locked; deferring prompt_start until unlock session=$currentSessionId"
            )
            return
        }
        Log.i(TAG, "Received prompt_start via presence beacon session=$currentSessionId")
        BootReceiver.showPromptOrPermissionFallback(this, "presence_beacon_prompt")
    }

    private fun scheduleNextBeacon(reason: String) {
        if (stopping || !AppPrefs.isPresenceEnabled(this)) return
        val delayMs = Random.nextLong(45_000L, 130_001L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        val alarmManager = getSystemService(AlarmManager::class.java)
        if (alarmManager != null) {
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAt,
                    beaconPendingIntent()
                )
                Log.i(TAG, "Next presence beacon in ${delayMs}ms (${delayMs / 1000}s): $reason")
                return
            } catch (e: Exception) {
                Log.w(TAG, "Failed to schedule beacon alarm; using Handler fallback", e)
            }
        }
        mainHandler.postDelayed({ sendBeacon("handler fallback") }, delayMs)
    }

    private fun beaconPendingIntent(): PendingIntent {
        val intent = Intent(this, PresenceService::class.java)
            .setAction(ACTION_BEACON)
        return PendingIntent.getForegroundService(
            this,
            REQUEST_BEACON,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelBeaconAlarm() {
        try {
            getSystemService(AlarmManager::class.java)?.cancel(beaconPendingIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel beacon alarm", e)
        }
    }

    private fun startNetworkMonitoring() {
        if (connectivityManager != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        networkAvailable = isCurrentlyNetworkAvailable(cm)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (stopping) return@post
                    val wasAvailable = networkAvailable
                    networkAvailable = true
                    Log.i(TAG, "Network available (wasAvailable=$wasAvailable)")
                    if (!wasAvailable && !beaconInFlight) {
                        sendBeacon("network available")
                    }
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    if (stopping) return@post
                    networkAvailable = isCurrentlyNetworkAvailable(cm)
                    if (!networkAvailable) {
                        Log.i(TAG, "Network lost; next beacon will retry")
                    }
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            Log.i(
                TAG,
                "Presence network monitoring started (available=$networkAvailable)"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register presence network callback", e)
        }
    }

    private fun stopNetworkMonitoring() {
        val cm = connectivityManager
        val callback = networkCallback
        networkCallback = null
        connectivityManager = null
        if (cm != null && callback != null) {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister presence network callback", e)
            }
        }
    }

    private fun isCurrentlyNetworkAvailable(cm: ConnectivityManager): Boolean {
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun canAttemptConnection(): Boolean {
        if (networkAvailable) return true
        // Local loopback signaling (used with `adb reverse` during testing)
        // does not require a default network from ConnectivityManager.
        return isLocalSignalingUrl()
    }

    private fun isLocalSignalingUrl(): Boolean {
        val raw = AppPrefs.signalingUrl(this)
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

    private fun appVersionName(): String = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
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

    private fun stopPresenceInternal(removeForeground: Boolean = true) {
        stopping = true
        isRunning = false
        beaconCall?.cancel()
        beaconCall = null
        beaconInFlight = false
        mainHandler.removeCallbacksAndMessages(null)
        cancelBeaconAlarm()
        stopNetworkMonitoring()
        pendingPromptWhileLocked = false
        if (foregroundStarted && removeForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
    }

    companion object {
        private const val TAG = "PresenceService"
        private const val CHANNEL_ID = "presence_service"
        const val NOTIFICATION_ID = 4204
        private const val REQUEST_BEACON = 7401
        private const val ACTION_BEACON = "com.lab.permsandbox.action.PRESENCE_BEACON"
        private const val BEACON_CONNECT_TIMEOUT_SECONDS = 5L
        private const val BEACON_WRITE_TIMEOUT_SECONDS = 5L
        private const val BEACON_READ_TIMEOUT_SECONDS = 8L
        private const val BEACON_CALL_TIMEOUT_SECONDS = 12L
        const val ACTION_START = "com.lab.permsandbox.action.START_PRESENCE"
        const val ACTION_STOP = "com.lab.permsandbox.action.STOP_PRESENCE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            if (!AppPrefs.isPresenceEnabled(context)) return
            val intent = Intent(context, PresenceService::class.java)
                .setAction(ACTION_START)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start PresenceService", e)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, PresenceService::class.java)
                .setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send stop to PresenceService", e)
                try {
                    context.stopService(Intent(context, PresenceService::class.java))
                } catch (_: Exception) {
                }
            }
        }
    }
}
