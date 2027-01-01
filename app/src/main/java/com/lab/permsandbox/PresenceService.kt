package com.lab.permsandbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.UserManager
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Lightweight foreground presence service. It keeps only a WebSocket to the
 * signaling server (no MediaProjection / WebRTC), registers this device as
 * standby, sends periodic ping/pong, reconnects automatically, and opens the
 * center prompt when the server sends prompt_start.
 */
class PresenceService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private var webSocket: WebSocket? = null
    private var stopping = false
    private var foregroundStarted = false
    private var connectionGeneration = 0
    private var reconnectAttempt = 0
    private var reconnectPending = false

    @Volatile
    private var networkAvailable = true
    @Volatile
    private var isConnecting = false
    @Volatile
    private var isConnected = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activeSessionId = ""
    private var activeIdentityKey = ""
    private var pendingPromptWhileLocked = false

    private val reconnectRunnable = Runnable {
        reconnectPending = false
        if (stopping) return@Runnable
        if (!canAttemptConnection()) {
            Log.i(TAG, "Waiting for network before presence reconnect")
            return@Runnable
        }
        connect("scheduled reconnect")
    }

    private val pingRunnable = object : Runnable {
        override fun run() {
            if (stopping) return
            val socket = webSocket
            if (socket != null && isConnected) {
                val ping = JSONObject()
                    .put("type", "ping")
                    .put("sessionId", activeSessionId)
                if (!socket.send(ping.toString())) {
                    Log.w(TAG, "Presence ping send failed; reconnecting")
                    dropSocketAndReconnect("ping send failed")
                    return
                }
                Log.d(TAG, "Presence ping sent")
            }
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppPrefs.ensureInitialized(this)
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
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
        startForegroundCompat()
        isRunning = true
        startNetworkMonitoring()
        val desiredIdentityKey = presenceIdentityKey()
        if (activeIdentityKey.isNotEmpty() && activeIdentityKey != desiredIdentityKey) {
            Log.i(TAG, "Presence identity/config changed; reconnecting with updated preferences")
            connectionGeneration += 1
            teardownSocket()
        }
        if (pendingPromptWhileLocked) {
            val userManager = getSystemService(UserManager::class.java)
            if (userManager?.isUserUnlocked != false) {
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
        }
        connect(if (intent == null) "service restarted" else "start requested")
        BootReceiver.schedulePresenceWatchdog(this)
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
                description = "Keeps the device available to receive stream prompts"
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
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("الحضور والاتصال")
            .setContentText(
                if (isConnected) "الجهاز جاهز لاستقبال طلب بدء البث"
                else "جارٍ الاتصال بخادم الإشارات..."
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update presence notification", e)
        }
    }

    private fun connect(reason: String) {
        if (stopping) return
        if (!AppPrefs.isPresenceEnabled(this)) {
            stopPresenceInternal()
            stopSelf()
            return
        }
        if (!canAttemptConnection()) {
            Log.i(TAG, "Network unavailable; waiting before presence connect ($reason)")
            return
        }
        if (isConnecting || isConnected) {
            Log.d(TAG, "Presence already connecting/connected; skipping ($reason)")
            return
        }

        val rawUrl = AppPrefs.signalingUrl(this)
        val roomId = AppPrefs.roomId(this)
        val deviceName = AppPrefs.deviceName(this)
        val sessionId = AppPrefs.sessionId(this)
        val wsUrl = buildPresenceUrl(rawUrl, roomId, deviceName, sessionId)
        if (wsUrl == null) {
            Log.e(TAG, "Invalid signaling URL for presence: $rawUrl")
            scheduleReconnect("invalid signaling URL")
            return
        }

        mainHandler.removeCallbacks(reconnectRunnable)
        reconnectPending = false
        connectionGeneration += 1
        val generation = connectionGeneration
        teardownSocket()
        activeSessionId = sessionId
        activeIdentityKey = presenceIdentityKey(rawUrl, roomId, deviceName, sessionId)
        isConnecting = true
        isConnected = false
        updateNotification()

        Log.i(TAG, "Connecting presence WebSocket ($reason): $wsUrl")
        val request = Request.Builder().url(wsUrl).build()
        val socket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        stopping ||
                        this@PresenceService.webSocket !== webSocket
                    ) {
                        try {
                            webSocket.close(1000, "stale presence")
                        } catch (_: Exception) {
                        }
                        return@post
                    }
                    isConnecting = false
                    isConnected = true
                    reconnectAttempt = 0
                    Log.i(TAG, "Presence WebSocket opened (HTTP ${response.code})")
                    registerPresence(webSocket, sessionId, deviceName)
                    mainHandler.removeCallbacks(pingRunnable)
                    mainHandler.postDelayed(pingRunnable, HEARTBEAT_INTERVAL_MS)
                    updateNotification()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@PresenceService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    handlePresenceMessage(text)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Presence WebSocket closing: $code $reason")
                try {
                    webSocket.close(1000, null)
                } catch (_: Exception) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@PresenceService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    Log.i(TAG, "Presence WebSocket closed: $code $reason")
                    dropSocketAndReconnect("closed $code")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@PresenceService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    val httpDetails = response?.let { " (HTTP ${it.code})" } ?: ""
                    Log.e(
                        TAG,
                        "Presence WebSocket failure$httpDetails url=$wsUrl",
                        t
                    )
                    dropSocketAndReconnect("failure ${t.message ?: t.javaClass.simpleName}")
                }
            }
        })
        webSocket = socket
    }

    private fun registerPresence(
        socket: WebSocket,
        sessionId: String,
        deviceName: String
    ) {
        val payload = JSONObject()
            .put("type", "presence_register")
            .put("sessionId", sessionId)
            .put("deviceName", deviceName)
            .put("state", "standby")
        if (socket.send(payload.toString())) {
            Log.i(
                TAG,
                "Sent presence_register session=$sessionId device=$deviceName state=standby"
            )
        } else {
            Log.w(TAG, "Failed to send presence_register; reconnecting")
            dropSocketAndReconnect("presence_register send failed")
        }
    }

    private fun handlePresenceMessage(text: String) {
        val message = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed presence message", e)
            return
        }
        when (message.optString("type")) {
            "prompt_start" -> {
                val requestedSessionId = message.optString("sessionId").trim()
                val currentSessionId = activeSessionId.ifEmpty {
                    AppPrefs.sessionId(this)
                }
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
                    return
                }
                val userManager = getSystemService(UserManager::class.java)
                if (userManager?.isUserUnlocked == false) {
                    pendingPromptWhileLocked = true
                    Log.i(
                        TAG,
                        "Device locked; deferring prompt_start until unlock " +
                            "session=$currentSessionId"
                    )
                    return
                }
                Log.i(TAG, "Received prompt_start via presence session=$currentSessionId")
                BootReceiver.showPromptOrPermissionFallback(this, "presence_prompt")
            }
            "presence_ack" -> Log.i(
                TAG,
                "Presence registered session=${message.optString("sessionId")} " +
                    "state=${message.optString("state")}"
            )
            "pong" -> Log.d(TAG, "Presence pong")
            "error" -> Log.w(TAG, "Presence server error: ${message.optString("message")}")
            else -> Log.d(TAG, "Ignoring presence message type: ${message.optString("type")}")
        }
    }

    private fun dropSocketAndReconnect(reason: String) {
        if (stopping) return
        isConnecting = false
        isConnected = false
        mainHandler.removeCallbacks(pingRunnable)
        val old = webSocket
        webSocket = null
        if (old != null) {
            try {
                old.cancel()
            } catch (_: Exception) {
            }
        }
        updateNotification()
        scheduleReconnect(reason)
    }

    private fun scheduleReconnect(reason: String) {
        if (stopping || !AppPrefs.isPresenceEnabled(this)) return
        if (!canAttemptConnection()) {
            Log.i(TAG, "Waiting for network before presence reconnect ($reason)")
            return
        }
        if (reconnectPending) return
        val index = reconnectAttempt.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)
        val delayMs = RECONNECT_DELAYS_MS[index]
        reconnectAttempt += 1
        reconnectPending = true
        Log.i(TAG, "Scheduling presence reconnect in ${delayMs}ms ($reason)")
        mainHandler.postDelayed(reconnectRunnable, delayMs)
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
                    if (!wasAvailable || webSocket == null) {
                        reconnectAttempt = 0
                        Log.i(TAG, "Network available; reconnecting presence immediately")
                        dropSocketAndReconnect("network available")
                    }
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    if (stopping) return@post
                    networkAvailable = isCurrentlyNetworkAvailable(cm)
                    if (!networkAvailable) {
                        Log.i(TAG, "Network lost; presence waiting for connectivity")
                        mainHandler.removeCallbacks(reconnectRunnable)
                        reconnectPending = false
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
            Log.i(TAG, "Presence network monitoring started (available=$networkAvailable)")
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

    private fun teardownSocket() {
        mainHandler.removeCallbacks(pingRunnable)
        val old = webSocket
        webSocket = null
        isConnecting = false
        isConnected = false
        if (old != null) {
            try {
                old.cancel()
            } catch (_: Exception) {
            }
        }
    }

    private fun stopPresenceInternal(removeForeground: Boolean = true) {
        stopping = true
        isRunning = false
        connectionGeneration += 1
        mainHandler.removeCallbacksAndMessages(null)
        reconnectPending = false
        teardownSocket()
        activeSessionId = ""
        activeIdentityKey = ""
        pendingPromptWhileLocked = false
        stopNetworkMonitoring()
        if (foregroundStarted && removeForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
    }

    private fun presenceIdentityKey(): String = presenceIdentityKey(
        AppPrefs.signalingUrl(this),
        AppPrefs.roomId(this),
        AppPrefs.deviceName(this),
        AppPrefs.sessionId(this)
    )

    private fun presenceIdentityKey(
        rawUrl: String,
        roomId: String,
        deviceName: String,
        sessionId: String
    ): String = listOf(rawUrl, roomId, deviceName, sessionId).joinToString("\u0000")

    private fun buildPresenceUrl(
        rawUrl: String,
        roomId: String,
        deviceName: String,
        sessionId: String
    ): String? {
        val trimmed = rawUrl.trim()
        val room = roomId.trim().ifEmpty { AppPrefs.DEFAULT_ROOM_ID }
        val device = deviceName.trim()
        val session = sessionId.trim()
        if (trimmed.isEmpty() || device.isEmpty() || session.isEmpty()) return null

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
        val path = base.encodedPath
        when {
            path.isEmpty() || path == "/" -> builder.encodedPath("/ws")
            path.endsWith("/ws/") -> builder.encodedPath(path.removeSuffix("/"))
        }
        builder.removeAllQueryParameters("roomId")
        builder.removeAllQueryParameters("room")
        builder.removeAllQueryParameters("room_id")
        builder.removeAllQueryParameters("role")
        builder.removeAllQueryParameters("sessionId")
        builder.removeAllQueryParameters("session_id")
        builder.removeAllQueryParameters("deviceName")
        builder.removeAllQueryParameters("device_name")
        builder.addQueryParameter("roomId", room)
        builder.addQueryParameter("role", "presence")
        builder.addQueryParameter("deviceName", device)
        builder.addQueryParameter("sessionId", session)
        return builder.build().toString()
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

    companion object {
        private const val TAG = "PresenceService"
        private const val CHANNEL_ID = "presence_service"
        const val NOTIFICATION_ID = 4204
        private const val PING_INTERVAL_SECONDS = 20L
        private const val HEARTBEAT_INTERVAL_MS = 25_000L
        private val RECONNECT_DELAYS_MS =
            longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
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
