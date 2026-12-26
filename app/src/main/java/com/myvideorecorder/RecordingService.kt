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
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.io.File
import java.nio.ByteBuffer
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class RecordingService : Service() {
    companion object {
        const val ACTION_START = "com.myvideorecorder.action.START"
        const val ACTION_PAUSE = "com.myvideorecorder.action.PAUSE"
        const val ACTION_RESUME = "com.myvideorecorder.action.RESUME"
        const val ACTION_STOP = "com.myvideorecorder.action.STOP"
        const val ACTION_SET_VOICE_EFFECT = "com.myvideorecorder.action.SET_VOICE_EFFECT"
        const val ACTION_SET_NOISE_REDUCTION = "com.myvideorecorder.action.SET_NOISE_REDUCTION"
        private const val CHANNEL_ID = "screen_recording"
        private const val NOTIFICATION_ID = 41
    }

    private var projection: MediaProjection? = null
    private var recorder: MediaRecorder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var outputUri: Uri? = null
    private var outputDescriptor: android.os.ParcelFileDescriptor? = null
    private var voiceAudioRecorder: VoiceAudioRecorder? = null
    private var temporaryVideoFile: File? = null
    private var temporaryAudioFile: File? = null
    private var effectRecording = false
    private var windowManager: WindowManager? = null
    private var overlay: FrameLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var timerView: TextView? = null
    private var pauseButton: TextView? = null
    private var expanded = true
    private var paused = false
    private var isRecording = false
    private var elapsedBeforePause = 0L
    private var segmentStartedAt = 0L
    private val timerHandler = Handler(Looper.getMainLooper())
    private val autoCollapseRunnable = Runnable {
        if (isRecording && expanded) setExpanded(false)
    }
    private fun resetAutoCollapse() {
        timerHandler.removeCallbacks(autoCollapseRunnable)
        if (isRecording && expanded) timerHandler.postDelayed(autoCollapseRunnable, 5_000L)
    }
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                updateTimer()
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            ACTION_SET_VOICE_EFFECT -> {
                val effect = intent.getStringExtra("voiceEffect") ?: "Обычный голос"
                if (isRecording && effectRecording) voiceAudioRecorder?.setEffect(effect)
                else if (!isRecording) stopSelf()
            }
            ACTION_SET_NOISE_REDUCTION -> {
                val enabled = intent.getBooleanExtra("noiseReductionEnabled", true)
                if (isRecording && effectRecording) voiceAudioRecorder?.setNoiseReduction(enabled)
                else if (!isRecording) stopSelf()
            }
            ACTION_START -> startCapture(intent)
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (isRecording) return
        createNotificationChannel()
        val micEnabled = intent.getBooleanExtra("micEnabled", true)
        val voiceEffect = intent.getStringExtra("voiceEffect") ?: "Обычный голос"
        val noiseReductionEnabled = intent.getBooleanExtra("noiseReductionEnabled", true)
        var voiceIsolationEnabled = micEnabled && intent.getBooleanExtra("voiceIsolationEnabled", false)
        var voiceEmbedding: VoiceLockState? = null
        var voiceModelFile: File? = null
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
            if (voiceIsolationEnabled) {
                try {
                    voiceEmbedding = VoiceLockEmbeddingStore.load(this)
                    check(voiceEmbedding != null) {
                        "Профиль голоса не найден. AI-изоляция будет отключена для этой записи."
                    }
                    voiceModelFile = VoiceLockModels.ensureFiles(this).separator
                } catch (error: Exception) {
                    voiceIsolationEnabled = false
                    voiceEmbedding = null
                    voiceModelFile = null
                    Toast.makeText(
                        this,
                        "AI-изоляция недоступна: ${error.localizedMessage ?: "ошибка модели"}. Запись продолжится без неё.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopRecording()
                }
            }, Handler(mainLooper))
            prepareRecorder(micEnabled, voiceEffect, noiseReductionEnabled, voiceIsolationEnabled, voiceEmbedding, voiceModelFile)
            isRecording = true
            paused = false
            elapsedBeforePause = 0L
            segmentStartedAt = SystemClock.elapsedRealtime()
            showOverlay()
            timerHandler.removeCallbacks(timerRunnable)
            timerHandler.post(timerRunnable)
            updateNotification("Идёт запись экрана")
        } catch (error: Exception) {
            Toast.makeText(this, "Не удалось начать запись: ${error.localizedMessage}", Toast.LENGTH_LONG).show()
            stopRecording()
        }
    }

    private fun prepareRecorder(
        micEnabled: Boolean,
        voiceEffect: String,
        noiseReductionEnabled: Boolean,
        voiceIsolationEnabled: Boolean,
        voiceEmbedding: VoiceLockState?,
        voiceModelFile: File?
    ) {
        val metrics = resources.displayMetrics
        val scale = minOf(1f, 1080f / maxOf(metrics.widthPixels, metrics.heightPixels).toFloat())
        val width = ((metrics.widthPixels * scale).toInt() / 2) * 2
        val height = ((metrics.heightPixels * scale).toInt() / 2) * 2

        val name = "MyVideoRecorder_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        outputUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Не удалось создать файл видео")
        effectRecording = micEnabled
        if (effectRecording) {
            temporaryVideoFile = File(cacheDir, "screen_${System.currentTimeMillis()}.mp4").also { it.delete() }
            temporaryAudioFile = File(cacheDir, "voice_${System.currentTimeMillis()}.mp4").also { it.delete() }
            voiceAudioRecorder = VoiceAudioRecorder(
                temporaryAudioFile!!,
                voiceEffect,
                noiseReductionEnabled,
                voiceIsolationEnabled,
                voiceEmbedding,
                voiceModelFile,
                onVoiceIsolationFallback = { message ->
                    Handler(mainLooper).post {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }
            )
        } else {
            outputDescriptor = contentResolver.openFileDescriptor(outputUri!!, "w")
                ?: error("Не удалось открыть файл видео")
        }

        val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        recorder = mediaRecorder
        mediaRecorder.apply {
            if (micEnabled && !effectRecording) setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (effectRecording) setOutputFile(temporaryVideoFile!!.absolutePath)
            else setOutputFile(outputDescriptor!!.fileDescriptor)
            setVideoSize(width.coerceAtLeast(2), height.coerceAtLeast(2))
            setVideoFrameRate(30)
            setVideoEncodingBitRate(6_000_000)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (micEnabled && !effectRecording) {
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
        if (effectRecording) voiceAudioRecorder?.start()
        mediaRecorder.start()
    }

    private fun pauseRecording() {
        if (!isRecording || paused) return
        try {
            recorder?.pause()
            voiceAudioRecorder?.pause()
            elapsedBeforePause += SystemClock.elapsedRealtime() - segmentStartedAt
            paused = true
            updateNotification("Запись на паузе")
            updateOverlayButtons()
            updateTimer()
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось приостановить запись", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resumeRecording() {
        if (!isRecording || !paused) return
        try {
            recorder?.resume()
            voiceAudioRecorder?.resume()
            segmentStartedAt = SystemClock.elapsedRealtime()
            paused = false
            updateNotification("Идёт запись экрана")
            updateOverlayButtons()
            timerHandler.removeCallbacks(timerRunnable)
            timerHandler.post(timerRunnable)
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
        timerHandler.removeCallbacks(timerRunnable)
        try {
            recorder?.stop()
            if (effectRecording) {
                voiceAudioRecorder?.stop()
                muxRecordedTracks(
                    temporaryVideoFile ?: error("Не найден временный видеофайл"),
                    temporaryAudioFile ?: error("Не найдена аудиодорожка"),
                    outputUri ?: error("Не найден файл результата")
                )
            }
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
            try { voiceAudioRecorder?.stop() } catch (_: Exception) { }
            voiceAudioRecorder = null
            temporaryVideoFile?.delete()
            temporaryVideoFile = null
            temporaryAudioFile?.delete()
            temporaryAudioFile = null
            effectRecording = false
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

    private fun muxRecordedTracks(videoFile: File, audioFile: File, destination: Uri) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        val descriptor = contentResolver.openFileDescriptor(destination, "w")
            ?: error("Не удалось открыть итоговый видеофайл")
        val muxer = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)
            val videoSourceTrack = (0 until videoExtractor.trackCount).firstOrNull {
                videoExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("В записи не найдена видеодорожка")
            val audioSourceTrack = (0 until audioExtractor.trackCount).firstOrNull {
                audioExtractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("В записи не найдена аудиодорожка")
            val videoTargetTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoSourceTrack))
            val audioTargetTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioSourceTrack))
            muxer.start()
            muxerStarted = true
            copyTrack(videoExtractor, videoSourceTrack, muxer, videoTargetTrack)
            copyTrack(audioExtractor, audioSourceTrack, muxer, audioTargetTrack)
        } finally {
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Exception) { }
            }
            muxer.release()
            videoExtractor.release()
            audioExtractor.release()
            descriptor.close()
        }
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        sourceTrack: Int,
        muxer: MediaMuxer,
        targetTrack: Int
    ) {
        extractor.selectTrack(sourceTrack)
        val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(targetTrack, buffer, info)
            extractor.advance()
        }
        extractor.unselectTrack(sourceTrack)
    }

    private fun showOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val root = FrameLayout(this)
        val panelSize = dp(132)
        val params = WindowManager.LayoutParams(
            panelSize,
            panelSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(180)
        }

        fun addRadialButton(
            label: String,
            centerX: Int,
            centerY: Int,
            color: Int,
            description: String,
            action: () -> Unit
        ): TextView {
            val size = dp(32)
            val button = circleButton(label, 32, color) {
                resetAutoCollapse()
                action()
            }.apply {
                contentDescription = description
                textSize = 19f
            }
            root.addView(button, FrameLayout.LayoutParams(size, size).apply {
                leftMargin = dp(centerX) - size / 2
                topMargin = dp(centerY) - size / 2
            })
            return button
        }

        pauseButton = addRadialButton("Ⅱ", 66, 18, Color.rgb(45, 43, 55), "Пауза") {
            if (paused) resumeRecording() else pauseRecording()
        }
        addRadialButton("■", 108, 42, Color.rgb(190, 43, 76), "Остановить и сохранить") {
            stopRecording()
        }
        addRadialButton("✎", 108, 90, Color.rgb(45, 43, 55), "Рисование") {
            Toast.makeText(this, "Рисование добавим отдельным этапом", Toast.LENGTH_SHORT).show()
        }
        addRadialButton("♫", 66, 114, Color.rgb(45, 43, 55), "Голосовые эффекты") {
            openVoiceStudio()
        }
        addRadialButton("◉", 24, 90, Color.rgb(45, 43, 55), "Лицевая камера") {
            Toast.makeText(this, "Лицевую камеру добавим отдельным этапом", Toast.LENGTH_SHORT).show()
        }
        addRadialButton("⌘", 24, 42, Color.rgb(45, 43, 55), "Дополнительные инструменты") {
            Toast.makeText(this, "Дополнительные инструменты добавим отдельным этапом", Toast.LENGTH_SHORT).show()
        }

        val center = TextView(this).apply {
            text = "00:00"
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = circleBackground(Color.rgb(28, 27, 36), Color.rgb(233, 45, 120), dp(2))
            elevation = dp(8).toFloat()
            setOnTouchListener(createDragTouchListener(root, params))
        }
        timerView = center
        root.addView(center, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER))

        overlay = root
        overlayParams = params
        expanded = true
        windowManager?.addView(root, params)
        setExpanded(false)
        updateTimer()
    }

    private fun openVoiceStudio() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_VOICE_STUDIO, true)
        }
        startActivity(intent)
    }

    private fun createDragTouchListener(
        view: View,
        params: WindowManager.LayoutParams
    ): View.OnTouchListener {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        return object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var initialX = 0
            private var initialY = 0
            private var dragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        resetAutoCollapse()
                        downX = event.rawX
                        downY = event.rawY
                        initialX = params.x
                        initialY = params.y
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        resetAutoCollapse()
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) dragging = true
                        if (dragging) {
                            params.x = initialX - dx.toInt()
                            params.y = (initialY + dy).toInt()
                            windowManager?.updateViewLayout(view, params)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging) setExpanded(!expanded) else resetAutoCollapse()
                        return true
                    }
                }
                return true
            }
        }
    }

    private fun circleButton(
        label: String,
        sizeDp: Int,
        color: Int,
        action: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 21f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = circleBackground(color, Color.TRANSPARENT, 0)
        elevation = dp(5).toFloat()
        setOnClickListener { action() }
        contentDescription = when (label) {
            "Ⅱ" -> "Пауза"
            "■" -> "Остановить и сохранить"
            "⌘" -> "Инструменты"
            else -> "Свернуть панель"
        }
    }

    private fun circleBackground(fill: Int, stroke: Int, strokeWidth: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            if (strokeWidth > 0) setStroke(strokeWidth, stroke)
        }

    private fun setExpanded(value: Boolean) {
        val root = overlay ?: return
        val params = overlayParams ?: return
        expanded = value
        timerHandler.removeCallbacks(autoCollapseRunnable)
        if (value) resetAutoCollapse()
        params.width = if (value) dp(132) else dp(46)
        params.height = if (value) dp(132) else dp(46)
        for (index in 0 until root.childCount) {
            val child = root.getChildAt(index)
            child.visibility = if (value || child === timerView) View.VISIBLE else View.GONE
        }
        timerView?.apply {
            textSize = if (value) 11f else 10f
            background = circleBackground(
                Color.rgb(28, 27, 36),
                Color.rgb(233, 45, 120),
                dp(2)
            )
            layoutParams = FrameLayout.LayoutParams(
                dp(46), dp(46),
                if (value) Gravity.CENTER else Gravity.CENTER
            )
        }
        try {
            windowManager?.updateViewLayout(root, params)
        } catch (_: Exception) {
        }
    }

    private fun updateTimer() {
        val elapsed = elapsedBeforePause +
            if (isRecording && !paused) SystemClock.elapsedRealtime() - segmentStartedAt else 0L
        val totalSeconds = (elapsed / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        timerView?.text = String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun updateOverlayButtons() {
        pauseButton?.apply {
            text = if (paused) "▶" else "Ⅱ"
            contentDescription = if (paused) "Продолжить запись" else "Пауза"
            alpha = 1f
        }
    }

    private fun removeOverlay() {
        timerHandler.removeCallbacks(timerRunnable)
        timerHandler.removeCallbacks(autoCollapseRunnable)
        overlay?.let { view ->
            try { windowManager?.removeView(view) } catch (_: Exception) { }
        }
        overlay = null
        overlayParams = null
        timerView = null
        pauseButton = null
        windowManager = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        timerHandler.removeCallbacks(timerRunnable)
        removeOverlay()
        super.onDestroy()
    }
}
