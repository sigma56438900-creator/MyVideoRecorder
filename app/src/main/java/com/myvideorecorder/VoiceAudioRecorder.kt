package com.myvideorecorder

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Captures microphone PCM, applies a selected voice effect, and encodes an AAC-only MP4 track.
 * The service muxes this track with the screen video when recording finishes.
 */
@OptIn(UnstableApi::class)
internal class VoiceAudioRecorder(
    private val outputFile: File,
    initialEffect: String,
    initialNoiseReduction: Boolean = true,
    private val initialVoiceIsolation: Boolean = false,
    private val initialVoiceState: VoiceLockState? = null,
    private val voiceModelFile: File? = null,
    private val onVoiceIsolationFallback: (String) -> Unit = {}
) {
    companion object {
        private const val SAMPLE_RATE = 44_100
        private const val BIT_RATE = 128_000
        private const val CHANNEL_COUNT = 1
        private const val PCM_ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var selectedEffect = initialEffect
    @Volatile private var noiseReductionEnabled = initialNoiseReduction

    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var voiceLockPipeline: VoiceLockAudioPipeline? = null
    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var audioTrack = -1
    private var muxerStarted = false
    private var captureThread: Thread? = null
    private var inputPresentationTimeUs = 0L
    private var modulatorPhase = 0.0
    private var previousInput = 0.0
    private var previousOutput = 0.0
    private var processorEffect = ""
    private var sonicActive = false
    private var stopCompleted = false
    private val sonic = SonicAudioProcessor()
    private val inputFormat = AudioProcessor.AudioFormat(
        SAMPLE_RATE, CHANNEL_COUNT, C.ENCODING_PCM_16BIT
    )

    fun start() {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, PCM_ENCODING
        )
        check(minBuffer > 0) { "Микрофон не поддерживает запись PCM" }

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            PCM_ENCODING,
            maxOf(minBuffer * 2, 8192)
        )
        check(record.state == AudioRecord.STATE_INITIALIZED) {
            record.release()
            "Не удалось инициализировать микрофон"
        }

        // Run Android's built-in noise suppressor before VoxLock as a light
        // microphone pre-filter. It is optional and remains controlled by the
        // existing Noise Reduction toggle; VoxLock still performs speaker isolation.
        if (noiseReductionEnabled && NoiseSuppressor.isAvailable()) {
            try {
                noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.also {
                    it.enabled = true
                }
            } catch (_: Exception) {
                noiseSuppressor = null
            }
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val audioMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            if (initialVoiceIsolation) {
                val state = requireNotNull(initialVoiceState) {
                    "Сначала запиши образец своего голоса в Voice Studio."
                }
                val model = requireNotNull(voiceModelFile) {
                    "Файл модели AI-изоляции не подготовлен."
                }
                voiceLockPipeline = VoiceLockAudioPipeline(VoiceLockProcessor(model, state))
            }
            record.startRecording()
        } catch (error: Exception) {
            try { codec.stop() } catch (_: Exception) { }
            codec.release()
            record.release()
            try { noiseSuppressor?.release() } catch (_: Exception) { }
            noiseSuppressor = null
            try { voiceLockPipeline?.close() } catch (_: Exception) { }
            voiceLockPipeline = null
            audioMuxer.release()
            throw error
        }

        audioRecord = record
        encoder = codec
        muxer = audioMuxer
        running = true
        captureThread = Thread({ captureLoop() }, "VoiceAudioCapture").also { it.start() }
    }

    fun setEffect(effect: String) {
        selectedEffect = effect
    }

    fun setNoiseReduction(enabled: Boolean) {
        noiseReductionEnabled = enabled
        try { noiseSuppressor?.enabled = enabled } catch (_: Exception) { }
    }

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    fun stop(): File {
        if (stopCompleted) return outputFile
        running = false
        captureThread?.join(5_000L)
        if (captureThread?.isAlive == true) {
            audioRecord?.stop()
            captureThread?.join(1_000L)
        }
        try { audioRecord?.stop() } catch (_: Exception) { }
        audioRecord?.release()
        audioRecord = null
        try { voiceLockPipeline?.close() } catch (_: Exception) { }
        voiceLockPipeline = null
        try { noiseSuppressor?.release() } catch (_: Exception) { }
        noiseSuppressor = null
        try { encoder?.stop() } catch (_: Exception) { }
        encoder?.release()
        encoder = null
        if (muxerStarted) {
            try { muxer?.stop() } catch (_: Exception) { }
        }
        muxer?.release()
        muxer = null
        check(outputFile.exists() && outputFile.length() > 0L) {
            "Не удалось создать аудиодорожку"
        }
        stopCompleted = true
        return outputFile
    }

    private fun captureLoop() {
        val record = audioRecord ?: return
        val codec = encoder ?: return
        val samples = ShortArray(2048)
        var slowVoiceIsolationBlocks = 0
        try {
            while (running) {
                val count = record.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count <= 0 || paused) continue

                val pipeline = voiceLockPipeline
                if (pipeline == null) {
                    writeProcessed(codec, process(samples, count))
                    continue
                }

                val startedAt = System.nanoTime()
                try {
                    val isolated = pipeline.process(samples, count)
                    if (isolated.isNotEmpty()) {
                        writeProcessed(codec, process(isolated, isolated.size))
                    }

                    val inputDurationNs = count.toLong() * 1_000_000_000L / SAMPLE_RATE
                    val processingDurationNs = System.nanoTime() - startedAt
                    if (processingDurationNs > inputDurationNs * 3L / 2L) {
                        slowVoiceIsolationBlocks++
                    } else {
                        slowVoiceIsolationBlocks = 0
                    }

                    if (slowVoiceIsolationBlocks >= 4) {
                        val tail = pipeline.flush()
                        if (tail.isNotEmpty()) {
                            writeProcessed(codec, process(tail, tail.size))
                        }
                        pipeline.close()
                        voiceLockPipeline = null
                        onVoiceIsolationFallback(
                            "AI-изоляция отключена: телефон не успевает обрабатывать звук в реальном времени. Запись продолжится без неё."
                        )
                    }
                } catch (error: Exception) {
                    try { pipeline.close() } catch (_: Exception) { }
                    voiceLockPipeline = null
                    onVoiceIsolationFallback(
                        "AI-изоляция не сработала: ${error.message ?: "ошибка модели"}. Запись продолжится без неё."
                    )
                    writeProcessed(codec, process(samples, count))
                }
            }

            val remainingPipeline = voiceLockPipeline
            if (remainingPipeline != null) {
                try {
                    val tail = remainingPipeline.flush()
                    if (tail.isNotEmpty()) {
                        writeProcessed(codec, process(tail, tail.size))
                    }
                } catch (error: Exception) {
                    onVoiceIsolationFallback(
                        "Не удалось обработать последние аудиоданные: ${error.message ?: "ошибка модели"}."
                    )
                } finally {
                    try { remainingPipeline.close() } catch (_: Exception) { }
                    voiceLockPipeline = null
                }
            }

            if (sonicActive) {
                sonic.queueEndOfStream()
                while (!sonic.isEnded) {
                    val pending = sonic.output
                    if (pending.hasRemaining()) {
                        val tail = ByteArray(pending.remaining())
                        pending.get(tail)
                        queuePcm(codec, tail)
                        drainEncoder(codec, endOfStream = false)
                    } else {
                        Thread.sleep(2L)
                    }
                }
            }
            queueEndOfStream(codec)
            drainEncoder(codec, endOfStream = true)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            running = false
        }
    }

    private fun writeProcessed(codec: MediaCodec, bytes: ByteArray) {
        if (bytes.isNotEmpty()) {
            queuePcm(codec, bytes)
            drainEncoder(codec, endOfStream = false)
        }
    }

    private fun process(input: ShortArray, count: Int): ByteArray {
        val effect = selectedEffect
        val pitch = when (effect) {
            "Взрослый голос" -> 0.84f
            "Низкий" -> 0.70f
            "Высокий" -> 1.25f
            "Мультяшный" -> 1.32f
            "Анонимный" -> 0.76f
            "Инопланетянин" -> 1.18f
            else -> 1.0f
        }

        if (effect != processorEffect) {
            sonic.reset()
            sonic.setSpeed(1.0f)
            sonic.setPitch(pitch)
            sonic.configure(inputFormat)
            sonicActive = sonic.isActive
            if (sonicActive) sonic.flush()
            processorEffect = effect
        }

        val pcm = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until count) {
            var value = input[i].toDouble()
            when (effect) {
                "Робот", "Анонимный", "Инопланетянин" -> {
                    val frequency = when (effect) {
                        "Робот" -> 42.0
                        "Анонимный" -> 28.0
                        else -> 76.0
                    }
                    val carrier = sin(modulatorPhase)
                    value *= (0.25 + 0.75 * carrier)
                    modulatorPhase += 2.0 * PI * frequency / SAMPLE_RATE
                    if (modulatorPhase >= 2.0 * PI) modulatorPhase -= 2.0 * PI
                }
                "Радио" -> {
                    val filtered = value - previousInput + 0.94 * previousOutput
                    previousInput = value
                    previousOutput = filtered
                    value = filtered.coerceIn(-18_000.0, 18_000.0)
                }
            }
            pcm.putShort(value.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
        pcm.flip()

        if (pitch == 1.0f) {
            val result = ByteArray(pcm.remaining())
            pcm.get(result)
            return result
        }

        sonic.queueInput(pcm)
        val output = sonic.output
        if (!output.hasRemaining()) return ByteArray(0)
        val result = ByteArray(output.remaining())
        output.get(result)
        return result
    }

    private fun queuePcm(codec: MediaCodec, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val inputIndex = codec.dequeueInputBuffer(10_000L)
            if (inputIndex < 0) {
                drainEncoder(codec, endOfStream = false)
                continue
            }
            val buffer = codec.getInputBuffer(inputIndex) ?: continue
            buffer.clear()
            val length = minOf(buffer.remaining(), bytes.size - offset)
            buffer.put(bytes, offset, length)
            val frames = length / 2
            codec.queueInputBuffer(
                inputIndex, 0, length, inputPresentationTimeUs, 0
            )
            inputPresentationTimeUs += frames * 1_000_000L / SAMPLE_RATE
            offset += length
        }
    }

    private fun queueEndOfStream(codec: MediaCodec) {
        var inputIndex = codec.dequeueInputBuffer(10_000L)
        while (inputIndex < 0) {
            drainEncoder(codec, endOfStream = false)
            inputIndex = codec.dequeueInputBuffer(10_000L)
        }
        codec.queueInputBuffer(
            inputIndex, 0, 0, inputPresentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM
        )
    }

    private fun drainEncoder(codec: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Формат AAC изменился после запуска мультиплексора" }
                    audioTrack = muxer!!.addTrack(codec.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                }
                outputIndex >= 0 -> {
                    val output = codec.getOutputBuffer(outputIndex)
                    if (output != null && info.size > 0 && muxerStarted &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        muxer!!.writeSampleData(audioTrack, output, info)
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (eos) return
                }
            }
        }
    }
}
