package com.lab.permsandbox

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.TimeUnit

/**
 * Streams the screen directly through WebRTC (MediaProjection -> ScreenCapturerAndroid
 * -> PeerConnection) using a WebSocket signaling server. No media file is written.
 *
 * Screen capture (MediaProjection, VirtualDisplay, VideoSource and VideoTrack) stays
 * alive for the whole requested streaming session. Only the network transport
 * (WebSocket + PeerConnection) is recreated when connectivity is lost.
 */
class ScreenStreamService : Service() {

    private data class StreamConfig(
        val rawUrl: String,
        val roomId: String,
        val deviceName: String,
        val sessionId: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    @Volatile
    private var peerConnection: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    @Volatile
    private var webSocket: WebSocket? = null

    private var isStreamingWanted = false
    private var streaming = false
    private var stopping = false
    private var foregroundStarted = false
    private var standbyMode = false

    @Volatile
    private var networkAvailable = true
    @Volatile
    private var signalingConnected = false
    @Volatile
    private var isConnecting = false
    @Volatile
    private var connectionGeneration = 0
    @Volatile
    private var peerConnectionId = 0
    private var reconnectAttempt = 0
    private var reconnectPending = false
    private var currentIceState: PeerConnection.IceConnectionState? = null

    private var activeSignalingUrl = ""
    private var activeRoomId = ""
    private var activeDeviceName = ""
    private var activeSessionId = ""

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val availableNetworks = mutableSetOf<Network>()
    private var wakeLock: PowerManager.WakeLock? = null

    private var remoteDescriptionSet = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()

    private val reconnectRunnable = Runnable {
        reconnectPending = false
        if (!isStreamingWanted || stopping) return@Runnable
        if (!canAttemptSignaling()) {
            lastStreamError = "Waiting for network"
            updateNotification()
            return@Runnable
        }
        connectSignaling()
    }

    private val iceFailureRunnable = Runnable {
        if (!isStreamingWanted || stopping) return@Runnable
        val state = currentIceState
        if (state == PeerConnection.IceConnectionState.DISCONNECTED ||
            state == PeerConnection.IceConnectionState.FAILED
        ) {
            Log.w(TAG, "ICE stayed $state for ${ICE_FAILURE_GRACE_MS}ms; reconnecting")
            handleTransportFailure(connectionGeneration, "ICE connection $state")
        }
    }

    private fun createPeerConnectionObserver(generation: Int, peerId: Int) = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {
            Log.d(TAG, "Signaling state: $newState")
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            mainHandler.post {
                if (generation != connectionGeneration || peerId != peerConnectionId) return@post
                currentIceState = newState
                Log.i(TAG, "ICE connection state: $newState")
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        mainHandler.removeCallbacks(iceFailureRunnable)
                        reconnectAttempt = 0
                        lastStreamError = null
                        updateNotification()
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED -> {
                        mainHandler.removeCallbacks(iceFailureRunnable)
                        mainHandler.postDelayed(iceFailureRunnable, ICE_FAILURE_GRACE_MS)
                    }
                    else -> Unit
                }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            Log.d(TAG, "ICE receiving: $receiving")
        }

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            Log.d(TAG, "ICE gathering state: $newState")
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null) return
            val candidateJson = JSONObject()
                .put("candidate", candidate.sdp)
                .put("sdpMid", candidate.sdpMid)
                .put("sdpMLineIndex", candidate.sdpMLineIndex)
            mainHandler.post {
                if (generation != connectionGeneration || peerId != peerConnectionId) return@post
                sendSignal(JSONObject().put("type", "ice-candidate").put("candidate", candidateJson))
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {
            Log.d(TAG, "ICE candidates removed")
        }

        override fun onAddStream(stream: MediaStream?) {
            Log.d(TAG, "Remote stream added")
        }

        override fun onRemoveStream(stream: MediaStream?) {
            Log.d(TAG, "Remote stream removed")
        }

        override fun onDataChannel(dataChannel: DataChannel?) {
            Log.d(TAG, "Data channel")
        }

        override fun onRenegotiationNeeded() {
            Log.d(TAG, "Renegotiation needed")
        }

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            Log.d(TAG, "Track added")
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            Log.d(TAG, "Track received")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            Log.w(TAG, "ScreenStreamService restarted with null intent")
            if (standbyMode) {
                startAsStandbyForeground()
                return START_STICKY
            }
            if (!isStreamingWanted || !streaming) {
                stopSelf()
                return START_NOT_STICKY
            }
            updateNotification()
            return START_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Stop requested by user")
                BootReceiver.cancelStandbyRetry(this)
                stopStreamInternal()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_HIDE_STANDBY -> {
                if (standbyMode && !isStreamingWanted && !streaming) {
                    Log.i(TAG, "Hiding standby notification for consent prompt")
                    if (foregroundStarted) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        foregroundStarted = false
                    }
                    standbyMode = false
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STANDBY -> {
                if (isStreamingWanted || streaming) {
                    Log.i(TAG, "Standby requested while streaming; keeping active stream")
                    updateNotification()
                } else {
                    Log.i(TAG, "Starting standby notification mode")
                    startAsStandbyForeground()
                }
                return START_STICKY
            }
            ACTION_START -> {
                BootReceiver.cancelStandbyRetry(this)
                standbyMode = false
                val roomId = intent.getStringExtra(EXTRA_ROOM_ID)?.trim().orEmpty()
                startAsForeground(roomId)
                if (!isStreamingWanted && !streaming) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    val signalingUrl = intent.getStringExtra(EXTRA_SIGNALING_URL).orEmpty()
                    if (resultCode != Activity.RESULT_OK || resultData == null) {
                        failAndStop("Screen capture permission result missing")
                    } else {
                        startStream(resultCode, resultData, signalingUrl, roomId)
                    }
                } else {
                    Log.i(TAG, "Stream already active; keeping existing capture session")
                    updateNotification()
                }
                return START_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopStreamInternal()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Screen Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun ensureStandbyNotificationChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        if (notificationManager.getNotificationChannel(STANDBY_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                STANDBY_CHANNEL_ID,
                "Live Stream Standby",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Post-reboot prompt to grant screen capture consent"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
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
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("البث الحي")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun buildStandbyNotification(text: String): Notification {
        val consentIntent = Intent(this, ConsentActivity::class.java).apply {
            action = ConsentActivity.ACTION_START_CONSENT
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val consentPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_START_CONSENT,
            consentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, STANDBY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("البث الحي - وضع الاستعداد")
            .setContentText(text)
            .setContentIntent(consentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_play),
                    STANDBY_ACTION_LABEL,
                    consentPendingIntent
                ).build()
            )
            .build()
    }

    private fun notificationStatusText(): String = when {
        standbyMode -> STANDBY_NOTIFICATION_TEXT
        !isStreamingWanted -> "تم إيقاف البث"
        !canAttemptSignaling() -> "في انتظار الإنترنت..."
        signalingConnected -> "متصل ويبث"
        isConnecting -> "جارٍ الاتصال..."
        else -> "جاري إعادة الاتصال..."
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        val notification = if (standbyMode) {
            buildStandbyNotification(notificationStatusText())
        } else {
            buildNotification(notificationStatusText())
        }
        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update stream notification", e)
        }
    }

    private fun startAsForeground(roomId: String) {
        ensureNotificationChannel()
        standbyMode = false
        val text = when {
            isStreamingWanted -> notificationStatusText()
            roomId.isNotEmpty() -> "جارٍ بدء البث إلى الغرفة $roomId"
            else -> "جارٍ بدء البث"
        }
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    @Suppress("DEPRECATION")
    private fun startAsStandbyForeground() {
        ensureStandbyNotificationChannel()
        standbyMode = true
        val notification = buildStandbyNotification(STANDBY_NOTIFICATION_TEXT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        val lock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:screen-stream"
        )
        lock.setReferenceCounted(false)
        lock.acquire()
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        wakeLock = null
        if (lock != null && lock.isHeld) {
            try {
                lock.release()
            } catch (e: Exception) {
                Log.w(TAG, "WakeLock release failed", e)
            }
        }
    }

    private fun isNetworkAvailable(cm: ConnectivityManager): Boolean {
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun canAttemptSignaling(): Boolean {
        if (networkAvailable) return true
        // Local loopback signaling (used with `adb reverse` during testing)
        // does not require a default network from ConnectivityManager.
        return isLocalSignalingUrl()
    }

    private fun isLocalSignalingUrl(): Boolean {
        val raw = activeSignalingUrl.ifEmpty {
            AppPrefs.prefs(applicationContext)
                .getString(PREF_SIGNALING_URL, null)
                ?.trim()
                .orEmpty()
        }
        if (raw.isEmpty()) return false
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

    private fun startNetworkMonitoring() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            networkAvailable = true
            return
        }
        connectivityManager = cm
        availableNetworks.clear()
        networkAvailable = isNetworkAvailable(cm)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (!isStreamingWanted || stopping) return@post
                    availableNetworks.add(network)
                    val wasUnavailable = !networkAvailable
                    networkAvailable = true
                    Log.i(TAG, "Network available: $network")
                    if (!signalingConnected && !isConnecting) {
                        cancelPendingReconnect()
                        reconnectAttempt = 0
                        Log.i(TAG, "Network restored; reconnecting signaling immediately")
                        connectSignaling()
                    } else if (wasUnavailable) {
                        updateNotification()
                    }
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    if (!isStreamingWanted || stopping) return@post
                    availableNetworks.remove(network)
                    if (availableNetworks.isNotEmpty()) {
                        Log.i(TAG, "Network lost but another network is still active: $network")
                        return@post
                    }
                    networkAvailable = false
                    Log.w(TAG, "Network lost: $network; waiting for network, capture stays active")
                    lastStreamError = "Waiting for network"
                    cancelPendingReconnect()
                    invalidateTransport("network lost")
                    updateNotification()
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback", e)
            networkAvailable = true
            connectivityManager = null
        }
    }

    private fun stopNetworkMonitoring() {
        val cm = connectivityManager
        val callback = networkCallback
        networkCallback = null
        connectivityManager = null
        availableNetworks.clear()
        if (cm != null && callback != null) {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister network callback", e)
            }
        }
    }

    private fun startStream(
        resultCode: Int,
        resultData: Intent,
        rawSignalingUrl: String,
        roomId: String
    ) {
        val deviceName = AppPrefs.deviceName(this)
        val sessionId = AppPrefs.sessionId(this)
        val wsUrl = buildSignalingUrl(rawSignalingUrl, roomId, deviceName, sessionId)
        if (wsUrl == null) {
            failAndStop("Invalid signaling URL: $rawSignalingUrl")
            return
        }
        if (resultCode != Activity.RESULT_OK || roomId.isEmpty()) {
            failAndStop("Invalid screen capture or roomId")
            return
        }

        try {
            if (!factoryInitialized) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                        .createInitializationOptions()
                )
                factoryInitialized = true
            }

            val egl = EglBase.create()
            eglBase = egl

            val factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
            peerConnectionFactory = factory

            val source = factory.createVideoSource(true)
            videoSource = source

            val helper = SurfaceTextureHelper.create("ScreenStreamCapture", egl.eglBaseContext)
            surfaceTextureHelper = helper

            val projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        Log.i(TAG, "MediaProjection stopped by system")
                        if (isStreamingWanted && !stopping) {
                            lastStreamError = "Screen capture stopped"
                            stopStreamInternal()
                            stopSelf()
                        }
                    }
                }
            }

            val capturer = ScreenCapturerAndroid(resultData, projectionCallback)
            screenCapturer = capturer
            capturer.initialize(helper, applicationContext, source.capturerObserver)

            val metrics = resources.displayMetrics
            val width = evenDimension(metrics.widthPixels)
            val height = evenDimension(metrics.heightPixels)
            capturer.startCapture(width, height, 30)

            val track = factory.createVideoTrack("screen-video", source)
            localVideoTrack = track
            track.setEnabled(true)

            activeSignalingUrl = rawSignalingUrl.trim()
            activeRoomId = roomId
            activeDeviceName = deviceName
            activeSessionId = sessionId
            saveStreamConfig(rawSignalingUrl, roomId)

            isStreamingWanted = true
            streaming = true
            isStreaming = true
            streamingRoomId = roomId
            lastRoomId = roomId
            lastSignalingServerUrl = rawSignalingUrl.trim()
            streamStartedAtMs = SystemClock.elapsedRealtime()
            lastStreamDurationSec = 0L
            lastStreamError = null
            reconnectAttempt = 0
            reconnectPending = false
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()

            acquireWakeLock()
            startNetworkMonitoring()
            updateNotification()

            Log.i(
                TAG,
                "Live stream started room=$roomId device=$deviceName session=$sessionId " +
                    "url=$wsUrl (${width}x$height)"
            )

            if (canAttemptSignaling()) {
                connectSignaling()
            } else {
                lastStreamError = "Waiting for network"
                updateNotification()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start live stream", e)
            failAndStop("Failed to start stream: ${e.message}")
        }
    }

    private fun saveStreamConfig(rawUrl: String, roomId: String) {
        val prefs = AppPrefs.prefs(applicationContext)
        prefs.edit()
            .putString(PREF_SIGNALING_URL, rawUrl.trim())
            .putString(PREF_ROOM_ID, roomId.trim())
            .apply()
    }

    private fun resolveStreamConfig(): StreamConfig? {
        val prefs = AppPrefs.prefs(applicationContext)
        val rawUrl = prefs.getString(PREF_SIGNALING_URL, null)?.trim().orEmpty()
            .ifEmpty { activeSignalingUrl }
        val roomId = prefs.getString(PREF_ROOM_ID, null)?.trim().orEmpty()
            .ifEmpty { activeRoomId }
        val deviceName = activeDeviceName.ifEmpty { currentDeviceName() }
        val sessionId = activeSessionId.ifEmpty {
            prefs.getString(AppPrefs.PREF_SESSION_ID, null)?.trim().orEmpty()
        }.ifEmpty { AppPrefs.sessionId(this) }
        if (rawUrl.isEmpty() || roomId.isEmpty() || deviceName.isEmpty() || sessionId.isEmpty()) {
            return null
        }
        return StreamConfig(rawUrl, roomId, deviceName, sessionId)
    }

    private fun connectSignaling() {
        if (!isStreamingWanted || stopping) return
        if (isConnecting || signalingConnected) {
            Log.d(TAG, "Signaling already connecting or connected; skipping connect")
            return
        }
        if (!canAttemptSignaling()) {
            lastStreamError = "Waiting for network"
            updateNotification()
            Log.i(TAG, "Waiting for network before connecting signaling")
            return
        }

        val config = resolveStreamConfig()
        if (config == null) {
            scheduleReconnect("Missing signaling configuration")
            return
        }
        val wsUrl = buildSignalingUrl(
            config.rawUrl,
            config.roomId,
            config.deviceName,
            config.sessionId
        )
        if (wsUrl == null) {
            lastStreamError = "Invalid signaling URL: ${config.rawUrl}"
            Log.e(TAG, lastStreamError!!)
            scheduleReconnect("Invalid signaling URL")
            return
        }

        mainHandler.removeCallbacks(iceFailureRunnable)
        connectionGeneration += 1
        val generation = connectionGeneration
        teardownTransport()

        activeSignalingUrl = config.rawUrl.trim()
        activeRoomId = config.roomId
        activeDeviceName = config.deviceName
        activeSessionId = config.sessionId
        streamingRoomId = config.roomId
        lastRoomId = config.roomId
        lastSignalingServerUrl = config.rawUrl.trim()

        if (!createPeerConnection(generation)) {
            handleTransportFailure(generation, "Failed to create PeerConnection")
            return
        }

        isConnecting = true
        signalingConnected = false
        updateNotification()
        Log.i(TAG, "Connecting signaling WebSocket: $wsUrl (attempt ${reconnectAttempt + 1})")

        val request = Request.Builder().url(wsUrl).build()
        val socket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        !isStreamingWanted ||
                        stopping ||
                        this@ScreenStreamService.webSocket !== webSocket
                    ) {
                        try {
                            webSocket.close(1000, "stale connection")
                        } catch (_: Exception) {
                        }
                        return@post
                    }
                    isConnecting = false
                    signalingConnected = true
                    reconnectAttempt = 0
                    lastStreamError = null
                    Log.i(TAG, "Signaling WebSocket opened (HTTP ${response.code})")
                    updateNotification()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@ScreenStreamService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    handleSignalMessage(text, generation)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "Signaling WebSocket closing: $code $reason")
                try {
                    webSocket.close(1000, null)
                } catch (_: Exception) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@ScreenStreamService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    Log.i(TAG, "Signaling WebSocket closed: $code $reason")
                    handleTransportFailure(generation, "Signaling connection closed ($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post {
                    if (generation != connectionGeneration ||
                        this@ScreenStreamService.webSocket !== webSocket
                    ) {
                        return@post
                    }
                    val httpDetails = response?.let {
                        " (HTTP ${it.code} ${it.message}, url=${it.request.url})"
                    } ?: " (url=$wsUrl)"
                    Log.e(TAG, "Signaling WebSocket failure$httpDetails", t)
                    handleTransportFailure(
                        generation,
                        "Signaling error: ${t.message ?: t.javaClass.simpleName}"
                    )
                }
            }
        })
        webSocket = socket
    }

    private fun createPeerConnection(generation: Int): Boolean {
        val factory = peerConnectionFactory ?: return false
        val track = localVideoTrack ?: return false
        val rtcConfig = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder(STUN_URL).createIceServer())
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        peerConnectionId += 1
        val peerId = peerConnectionId
        val pc = try {
            factory.createPeerConnection(rtcConfig, createPeerConnectionObserver(generation, peerId))
        } catch (e: Exception) {
            Log.e(TAG, "PeerConnection creation failed", e)
            null
        } ?: return false

        peerConnection = pc
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        currentIceState = PeerConnection.IceConnectionState.NEW
        return try {
            track.setEnabled(true)
            pc.addTrack(track, listOf("screen-stream"))
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach video track to PeerConnection", e)
            peerConnection = null
            try {
                pc.close()
            } catch (_: Exception) {
            }
            try {
                pc.dispose()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun resetPeerConnection(generation: Int) {
        if (generation != connectionGeneration || !isStreamingWanted || stopping) return
        mainHandler.removeCallbacks(iceFailureRunnable)
        currentIceState = null
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()
        val pc = peerConnection
        peerConnection = null
        peerConnectionId += 1
        if (pc != null) {
            try {
                pc.close()
            } catch (_: Exception) {
            }
            try {
                pc.dispose()
            } catch (_: Exception) {
            }
        }
        if (signalingConnected) {
            if (!createPeerConnection(generation)) {
                handleTransportFailure(generation, "Failed to recreate PeerConnection")
            }
        }
    }

    private fun teardownTransport() {
        mainHandler.removeCallbacks(iceFailureRunnable)
        currentIceState = null
        isConnecting = false
        signalingConnected = false
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        val socket = webSocket
        webSocket = null
        if (socket != null) {
            try {
                socket.close(1000, "transport reset")
            } catch (_: Exception) {
            }
        }

        val pc = peerConnection
        peerConnection = null
        peerConnectionId += 1
        if (pc != null) {
            try {
                pc.close()
            } catch (_: Exception) {
            }
            try {
                pc.dispose()
            } catch (_: Exception) {
            }
        }
    }

    private fun invalidateTransport(@Suppress("UNUSED_PARAMETER") reason: String) {
        connectionGeneration += 1
        teardownTransport()
    }

    private fun handleTransportFailure(generation: Int, reason: String) {
        if (generation != connectionGeneration) return
        if (!isStreamingWanted || stopping) return
        Log.w(TAG, "Transport failure: $reason")
        invalidateTransport(reason)
        if (!canAttemptSignaling()) {
            lastStreamError = "Waiting for network"
            updateNotification()
            return
        }
        lastStreamError = reason
        scheduleReconnect(reason)
    }

    private fun cancelPendingReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable)
        reconnectPending = false
    }

    private fun scheduleReconnect(reason: String) {
        if (!isStreamingWanted || stopping) return
        if (!canAttemptSignaling()) {
            lastStreamError = "Waiting for network"
            updateNotification()
            return
        }
        if (reconnectPending) return
        val index = reconnectAttempt.coerceIn(0, RECONNECT_DELAYS_MS.lastIndex)
        val delayMs = RECONNECT_DELAYS_MS[index]
        reconnectAttempt += 1
        reconnectPending = true
        lastStreamError = "Reconnecting in ${delayMs / 1000}s ($reason)"
        Log.i(TAG, "Scheduling reconnect in ${delayMs}ms (attempt $reconnectAttempt): $reason")
        updateNotification()
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun handleSignalMessage(text: String, generation: Int) {
        if (generation != connectionGeneration) return
        val message = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed signaling message", e)
            return
        }

        when (message.optString("type")) {
            "peer-joined" -> {
                val role = message.optString("role", "viewer")
                Log.i(TAG, "Peer joined: $role")
                if (role == "viewer") {
                    createOffer(generation)
                }
            }
            "answer" -> handleRemoteAnswer(generation, message)
            "ice-candidate" -> handleRemoteIceCandidate(generation, message)
            "peer-left" -> {
                Log.i(TAG, "Peer left")
                val role = message.optString("role", "viewer")
                if (role == "viewer") {
                    resetPeerConnection(generation)
                }
            }
            "prompt_start" -> handlePromptStart(message)
            "error" -> Log.w(TAG, "Signaling server error: ${message.optString("message")}")
            else -> Log.d(TAG, "Ignoring signaling type: ${message.optString("type")}")
        }
    }

    private fun handlePromptStart(message: JSONObject) {
        val requestedSessionId = message.optString("sessionId").trim()
        if (requestedSessionId.isNotEmpty() &&
            activeSessionId.isNotEmpty() &&
            requestedSessionId != activeSessionId
        ) {
            Log.w(
                TAG,
                "Ignoring prompt_start for session=$requestedSessionId active=$activeSessionId"
            )
            return
        }
        Log.i(TAG, "Received prompt_start for session=${requestedSessionId.ifEmpty { activeSessionId }}")
        BootReceiver.showPromptOrPermissionFallback(this, "prompt_start")
    }

    private fun onCurrentConnection(
        generation: Int,
        pc: PeerConnection,
        action: () -> Unit
    ) {
        mainHandler.post {
            if (generation == connectionGeneration &&
                peerConnection === pc &&
                isStreamingWanted &&
                !stopping
            ) {
                action()
            }
        }
    }

    private fun createOffer(generation: Int) {
        val pc = peerConnection ?: return
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) {
                if (description == null) return
                onCurrentConnection(generation, pc) {
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            onCurrentConnection(generation, pc) {
                                sendSignal(
                                    JSONObject()
                                        .put("type", "offer")
                                        .put("sdp", description.description)
                                )
                                Log.i(TAG, "Offer sent")
                            }
                        }

                        override fun onCreateSuccess(sdp: SessionDescription?) {}
                        override fun onCreateFailure(error: String?) {
                            Log.e(TAG, "createOffer failure: $error")
                        }

                        override fun onSetFailure(error: String?) {
                            Log.e(TAG, "setLocalDescription failure: $error")
                        }
                    }, description)
                }
            }

            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "createOffer failure: $error")
            }

            override fun onSetFailure(error: String?) {}
        }, constraints)
    }

    private fun handleRemoteAnswer(generation: Int, message: JSONObject) {
        val pc = peerConnection ?: return
        val sdpText = extractSdp(message.opt("sdp") ?: message.opt("description"))
        if (sdpText == null) {
            Log.w(TAG, "Answer message missing SDP")
            return
        }

        val answer = SessionDescription(SessionDescription.Type.ANSWER, sdpText)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {}
            override fun onSetSuccess() {
                onCurrentConnection(generation, pc) {
                    Log.i(TAG, "Remote answer set")
                    remoteDescriptionSet = true
                    val queued = pendingRemoteCandidates.toList()
                    pendingRemoteCandidates.clear()
                    queued.forEach { candidate ->
                        try {
                            pc.addIceCandidate(candidate)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to add queued ICE candidate", e)
                        }
                    }
                }
            }

            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) {
                Log.e(TAG, "setRemoteDescription(ANSWER) failure: $error")
            }
        }, answer)
    }

    private fun extractSdp(value: Any?): String? = when (value) {
        is String -> value.takeIf { it.isNotBlank() }
        is JSONObject -> value.optString("sdp").takeIf { it.isNotBlank() }
        else -> null
    }

    private fun handleRemoteIceCandidate(generation: Int, message: JSONObject) {
        if (generation != connectionGeneration) return
        val pc = peerConnection ?: return
        val value = message.opt("candidate")
        val candidate = when (value) {
            is JSONObject -> {
                val sdp = value.optString("candidate")
                if (sdp.isEmpty()) {
                    null
                } else {
                    IceCandidate(
                        value.optString("sdpMid"),
                        value.optInt("sdpMLineIndex", 0),
                        sdp
                    )
                }
            }
            is String -> if (value.isEmpty()) null else IceCandidate("", 0, value)
            else -> null
        } ?: return

        if (!remoteDescriptionSet) {
            pendingRemoteCandidates.add(candidate)
            return
        }
        try {
            pc.addIceCandidate(candidate)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add remote ICE candidate", e)
        }
    }

    private fun sendSignal(message: JSONObject) {
        val socket = webSocket
        if (socket == null) {
            Log.w(TAG, "Cannot send signal: WebSocket not ready")
            return
        }
        if (!socket.send(message.toString())) {
            Log.w(TAG, "Failed to enqueue signal: ${message.optString("type")}")
            if (isStreamingWanted && !stopping) {
                handleTransportFailure(connectionGeneration, "Failed to send signaling message")
            }
        }
    }

    private fun failAndStop(message: String) {
        lastStreamError = message
        Log.e(TAG, message)
        stopStreamInternal()
        stopSelf()
    }

    private fun stopStreamInternal() {
        if (stopping) return
        stopping = true
        isStreamingWanted = false
        cancelPendingReconnect()
        mainHandler.removeCallbacks(iceFailureRunnable)
        stopNetworkMonitoring()
        connectionGeneration += 1
        teardownTransport()
        releaseWakeLock()

        if (streamStartedAtMs > 0L) {
            lastStreamDurationSec =
                (SystemClock.elapsedRealtime() - streamStartedAtMs) / 1000L
            streamStartedAtMs = 0L
        }
        streaming = false
        isStreaming = false
        standbyMode = false
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        try {
            screenCapturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(TAG, "ScreenCapturer stop failed", e)
        }
        try {
            screenCapturer?.dispose()
        } catch (_: Exception) {
        }
        screenCapturer = null

        try {
            localVideoTrack?.dispose()
        } catch (_: Exception) {
        }
        localVideoTrack = null

        try {
            videoSource?.dispose()
        } catch (_: Exception) {
        }
        videoSource = null

        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        surfaceTextureHelper = null

        try {
            peerConnectionFactory?.dispose()
        } catch (_: Exception) {
        }
        peerConnectionFactory = null

        try {
            eglBase?.release()
        } catch (_: Exception) {
        }
        eglBase = null

        streamingRoomId = null
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopping = false
        Log.i(TAG, "Live stream stopped and capture released")
    }

    private fun evenDimension(value: Int): Int {
        val even = value - (value % 2)
        return if (even >= 2) even else 2
    }

    private fun buildSignalingUrl(
        rawUrl: String,
        roomId: String,
        deviceName: String,
        sessionId: String
    ): String? {
        val trimmed = rawUrl.trim()
        val room = roomId.trim()
        val device = deviceName.trim()
        val session = sessionId.trim()
        if (trimmed.isEmpty() || room.isEmpty() || device.isEmpty() || session.isEmpty()) return null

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

        // Replace any room/role/session values copied from a browser URL instead of
        // appending duplicates. This app always acts as the sender.
        builder.removeAllQueryParameters("roomId")
        builder.removeAllQueryParameters("room")
        builder.removeAllQueryParameters("room_id")
        builder.removeAllQueryParameters("role")
        builder.removeAllQueryParameters("sessionId")
        builder.removeAllQueryParameters("session_id")
        builder.removeAllQueryParameters("deviceName")
        builder.removeAllQueryParameters("device_name")
        builder.addQueryParameter("roomId", room)
        builder.addQueryParameter("role", "sender")
        builder.addQueryParameter("deviceName", device)
        builder.addQueryParameter("sessionId", session)
        return builder.build().toString()
    }

    private fun currentDeviceName(): String = AppPrefs.deviceName(applicationContext)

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
        private const val TAG = "PermSandboxStream"
        private const val CHANNEL_ID = "live_screen_stream"
        private const val STANDBY_CHANNEL_ID = "live_screen_stream_standby"
        const val NOTIFICATION_ID = 4202
        private const val REQUEST_START_CONSENT = 7302
        private const val STANDBY_ACTION_LABEL = "أهلا بك ابدأ باستخدام"
        private const val STUN_URL = "stun:stun.l.google.com:19302"
        const val PREFS_NAME = "perm_sandbox_stream_prefs"
        const val PREF_STANDBY_ON_BOOT = "standby_on_boot"
        const val PREF_STANDBY_RETRY_DELAY_MS = "standby_retry_delay_ms"
        const val DEFAULT_STANDBY_RETRY_DELAY_MS = 45_000L
        const val PREF_SIGNALING_URL = "signaling_url"
        const val PREF_ROOM_ID = "room_id"
        private const val STANDBY_NOTIFICATION_TEXT =
            "اضغط «أهلا بك ابدأ باستخدام» لمنح إذن MediaProjection وبدء البث"
        private const val PING_INTERVAL_SECONDS = 20L
        private const val ICE_FAILURE_GRACE_MS = 5000L
        private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L)

        const val ACTION_START = "com.lab.permsandbox.action.START_STREAM"
        const val ACTION_STOP = "com.lab.permsandbox.action.STOP_STREAM"
        const val ACTION_STANDBY = "com.lab.permsandbox.action.STANDBY_STREAM"
        const val ACTION_HIDE_STANDBY = "com.lab.permsandbox.action.HIDE_STANDBY"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SIGNALING_URL = "signaling_url"
        const val EXTRA_ROOM_ID = "room_id"

        @Volatile
        private var factoryInitialized = false

        @Volatile
        var isStreaming: Boolean = false
            private set

        @Volatile
        var streamingRoomId: String? = null
            private set

        @Volatile
        var lastSignalingServerUrl: String? = null
            private set

        @Volatile
        var lastRoomId: String? = null
            private set

        @Volatile
        var lastStreamDurationSec: Long = 0L
            private set

        @Volatile
        private var streamStartedAtMs: Long = 0L

        @Volatile
        var lastStreamError: String? = null
            private set

        fun start(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            signalingUrl: String,
            roomId: String
        ) {
            val intent = Intent(context, ScreenStreamService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
                .putExtra(EXTRA_SIGNALING_URL, signalingUrl)
                .putExtra(EXTRA_ROOM_ID, roomId)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenStreamService::class.java)
                .setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun startStandby(context: Context) {
            val intent = Intent(context, ScreenStreamService::class.java)
                .setAction(ACTION_STANDBY)
            context.startForegroundService(intent)
        }

        fun hideStandby(context: Context) {
            val intent = Intent(context, ScreenStreamService::class.java)
                .setAction(ACTION_HIDE_STANDBY)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to hide standby notification", e)
            }
        }
    }
}
