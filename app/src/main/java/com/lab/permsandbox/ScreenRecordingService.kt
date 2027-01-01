package com.lab.permsandbox

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.File

class ScreenRecordingService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var outputPath: String? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                stopRecording()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_START -> {
                startAsForeground()
                if (!isRecording) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    if (resultCode != Activity.RESULT_OK || resultData == null) {
                        Log.w(TAG, "Missing screen capture permission result")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    startRecording(resultCode, resultData)
                }
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notificationManager = getSystemService(NotificationManager::class.java)
        if (notificationManager?.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Recording",
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager?.createNotificationChannel(channel)
        }

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Screen recording")
            .setContentText("Recording screen in PermSandbox")
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startRecording(resultCode: Int, resultData: Intent) {
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        if (projectionManager == null) {
            Log.e(TAG, "MediaProjectionManager unavailable")
            stopSelf()
            return
        }

        var recorder: MediaRecorder? = null
        var file: File? = null
        try {
            val moviesDir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            if (!moviesDir.exists()) moviesDir.mkdirs()
            file = File(moviesDir, "session_${System.currentTimeMillis()}.mp4")

            val metrics = resources.displayMetrics
            val width = evenDimension(metrics.widthPixels)
            val height = evenDimension(metrics.heightPixels)
            val density = metrics.densityDpi

            val newRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            newRecorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            newRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            newRecorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            newRecorder.setVideoSize(width, height)
            newRecorder.setVideoFrameRate(30)
            newRecorder.setVideoEncodingBitRate(6_000_000)
            newRecorder.setOutputFile(file.absolutePath)
            newRecorder.prepare()
            recorder = newRecorder

            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                Log.e(TAG, "Failed to obtain MediaProjection")
                newRecorder.release()
                file.delete()
                stopSelf()
                return
            }
            mediaProjection = projection
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!stopping) {
                        stopRecording()
                    }
                }
            }, Handler(Looper.getMainLooper()))

            virtualDisplay = projection.createVirtualDisplay(
                "PermSandboxScreen",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newRecorder.surface,
                null,
                null
            )
            mediaRecorder = newRecorder
            outputPath = file.absolutePath
            newRecorder.start()
            isRecording = true
            Log.i(TAG, "Recording started: ${file.absolutePath} (${width}x$height)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen recording", e)
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
            mediaRecorder = null
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null
            try {
                mediaProjection?.stop()
            } catch (_: Exception) {
            }
            mediaProjection = null
            outputPath = null
            file?.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun evenDimension(value: Int): Int {
        val even = value - (value % 2)
        return if (even >= 2) even else 2
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        stopping = true

        try {
            mediaRecorder?.stop()
        } catch (e: RuntimeException) {
            Log.e(TAG, "MediaRecorder.stop failed", e)
        }

        try {
            mediaRecorder?.reset()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        val path = outputPath
        outputPath = null
        if (path != null) {
            val recordedFile = File(path)
            lastRecordingPath = recordedFile.absolutePath
            lastRecordingBytes = if (recordedFile.exists()) recordedFile.length() else 0L
            Log.i(TAG, "Recording stopped: $lastRecordingPath ($lastRecordingBytes bytes)")
        } else {
            Log.i(TAG, "Recording stopped without output path")
        }
        stopping = false
    }

    companion object {
        private const val TAG = "PermSandboxRecord"
        private const val CHANNEL_ID = "screen_recording"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_START = "com.lab.permsandbox.action.START_RECORDING"
        const val ACTION_STOP = "com.lab.permsandbox.action.STOP_RECORDING"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var lastRecordingPath: String? = null
            private set

        @Volatile
        var lastRecordingBytes: Long = 0L
            private set

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, ScreenRecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenRecordingService::class.java)
                .setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
