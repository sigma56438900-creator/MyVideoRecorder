package com.myvideorecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : Service() {
    companion object {
        const val ACTION_START = "com.myvideorecorder.action.START"
        const val ACTION_PAUSE = "com.myvideorecorder.action.PAUSE"
        const val ACTION_RESUME = "com.myvideorecorder.action.RESUME"
        const val ACTION_STOP = "com.myvideorecorder.action.STOP"
        private const val CHANNEL_ID = "screen_recording"
        private const val NOTIFICATION_ID = 41
    }

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputUri: Uri? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var windowManager: WindowManager? = null
    private var overlay: LinearLayout? = null
    private var paused = false
    private var isRecording = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            ACTION_START -> startCapture(intent)
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (isRecording) return
        createNotificationChannel()
        val micEnabled = intent.getBooleanExtra("micEnabled", true)
        val notification = buildNotification("Подготовка записи…")
        val serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (micEnabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> startForeground(
                NOTIFICATION_ID, notification, serviceTypes
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> startForeground(
                NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            else -> startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent.getIntExtra("resultCode", 0)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("projectionData", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("projectionData")
        }
        if (data == null) {
            stopSelf()
            return
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecording()
                }
            }, android.os.Handler(mainLooper))
            prepareRecorder(micEnabled)
            showOverlay()
            isRecording = true
            updateNotification("Идёт запись экрана")
        } catch (error: Exception) {
            Toast.makeText(this, "Не удалось начать запись: ${error.localizedMessage}", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    private fun prepareRecorder(micEnabled: Boolean) {
        val metrics = resources.displayMetrics
        val scale = minOf(1f, 1080f / maxOf(metrics.widthPixels, metrics.heightPixels).toFloat())
        val width = ((metrics.widthPixels * scale).toInt() / 2) * 2
        val height = ((metrics.heightPixels * scale).toInt() / 2) * 2

        val name = "MyVideoRecorder_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MyVideoRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Не удалось создать файл видео")
        outputDescriptor = contentResolver.openFileDescriptor(outputUri!!, "w")
            ?: error("Не удалось открыть файл видео")

        val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        recorder = mediaRecorder
        mediaRecorder.apply {
            if (micEnabled) setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputDescriptor!!.fileDescriptor)
            setVideoSize(width.coerceAtLeast(2), height.coerceAtLeast(2))
            setVideoFrameRate(30)
            setVideoEncodingBitRate(6_000_000)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (micEnabled) {
                setAudioEncodingBitRate(128_000)
                setAudioSamplingRate(44_100)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            }
            prepare()
        }

        virtualDisplay = projection?.createVirtualDisplay(
            "MyVideoRecorder",
            width.coerceAtLeast(2),
            height.coerceAtLeast(2),
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mediaRecorder.surface,
            null,
            null
        )
        mediaRecorder.start()
    }

    private fun pauseRecording() {
        if (!isRecording || paused) return
        try {
            recorder?.pause()
            paused = true
            updateNotification("Запись на паузе")
            updateOverlayButtons()
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось приостановить запись", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resumeRecording() {
        if (!isRecording || !paused) return
        try {
            recorder?.resume()
            paused = false
            updateNotification("Идёт запись экрана")
            updateOverlayButtons()
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось продолжить запись", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        if (!isRecording && recorder == null && outputUri == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        isRecording = false
        try {
            recorder?.stop()
            outputUri?.let { uri ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, values, null, null)
                }
            }
        } catch (_: Exception) {
            outputUri?.let { contentResolver.delete(it, null, null) }
            Toast.makeText(this, "Запись не удалось сохранить", Toast.LENGTH_LONG).show()
        } finally {
            removeOverlay()
            virtualDisplay?.release()
            virtualDisplay = null
            recorder?.reset()
            recorder?.release()
            recorder = null
            outputDescriptor?.close()
            outputDescriptor = null
            projection?.stop()
            projection = null
            outputUri = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun showOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 8, 8, 8)
            setBackgroundColor(android.graphics.Color.argb(225, 22, 21, 29))
        }
        val bubble = TextView(this).apply {
            text = "●"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.rgb(245, 65, 115))
            setPadding(12, 4, 12, 4)
            setOnClickListener {
                val controls = root.getChildAt(1)
                controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.addView(controlButton("Ⅱ") { pauseRecording() })
        controls.addView(controlButton("▶") { resumeRecording() })
        controls.addView(controlButton("■") { stopRecording() })
        controls.visibility = View.GONE
        root.addView(bubble)
        root.addView(controls)

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 18
            y = 180
        }
        root.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var downX = 0f
            private var downY = 0f
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = layoutParams.x
                        startY = layoutParams.y
                        downX = event.rawX
                        downY = event.rawY
                        return false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        layoutParams.x = (startX - (event.rawX - downX)).toInt()
                        layoutParams.y = (startY + (event.rawY - downY)).toInt()
                        windowManager?.updateViewLayout(root, layoutParams)
                        return true
                    }
                }
                return false
            }
        })
        overlay = root
        windowManager?.addView(root, layoutParams)
    }

    private fun controlButton(label: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setPadding(13, 8, 13, 8)
            setOnClickListener { action() }
        }

    private fun updateOverlayButtons() {
        overlay?.let { root ->
            val controls = root.getChildAt(1) as? LinearLayout ?: return
            controls.getChildAt(0)?.alpha = if (paused) 0.45f else 1f
            controls.getChildAt(1)?.alpha = if (paused) 1f else 0.45f
        }
    }

    private fun removeOverlay() {
        overlay?.let { view ->
            try { windowManager?.removeView(view) } catch (_: Exception) { }
        }
        overlay = null
        windowManager = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Запись экрана", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("MyVideoRecorder")
            .setContentText(text)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Стоп", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        removeOverlay()
        super.onDestroy()
    }
}
