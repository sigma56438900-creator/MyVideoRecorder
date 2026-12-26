package com.myvideorecorder

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class VoiceLockTensor(
    val values: FloatArray,
    val shape: LongArray
)

internal data class VoiceLockState(
    val enrollN: VoiceLockTensor,
    val key: VoiceLockTensor,
    val value: VoiceLockTensor
)

/**
 * Streaming VoxLock target-speaker extraction.
 *
 * The model receives 16 kHz mono float audio and a locally enrolled voice state.
 * It returns the enrolled speaker while suppressing other speakers and background audio.
 */
internal class VoiceLockProcessor(
    modelFile: File,
    voiceState: VoiceLockState,
    threads: Int = 4
) : Closeable {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val ENROLLMENT_RECORD_SECONDS = 5
        private const val ENROLLMENT_SECONDS = 3
        private const val HOP = 256
        private const val NFFT = 512
        private const val PAD = 256
        private const val MAX_FRAMES_PER_RUN = 100
        private const val GAIN = -0.5f
        private val WINDOW_SQUARED = FloatArray(NFFT) { index ->
            val hann = 0.5 - 0.5 * kotlin.math.cos(2.0 * PI * index / NFFT)
            (hann * hann).toFloat()
        }

        fun createVoiceState(enrollmentModel: File, pcm16: ShortArray): VoiceLockState {
            val sample = loudestThreeSeconds(pcm16)
            val normalized = FloatArray(sample.size) { sample[it] / 32768f }
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
            }
            val session = try {
                env.createSession(enrollmentModel.absolutePath, options)
            } finally {
                options.close()
            }
            val input = createTensor(env, normalized, longArrayOf(1, normalized.size.toLong()))
            return try {
                val result = session.run(mapOf("enroll" to input))
                try {
                    VoiceLockState(
                        readTensor(result, "enroll_n"),
                        readTensor(result, "k"),
                        readTensor(result, "v")
                    )
                } finally {
                    result.close()
                }
            } finally {
                input.close()
                session.close()
                sample.fill(0)
                normalized.fill(0f)
            }
        }

        private fun loudestThreeSeconds(samples: ShortArray): ShortArray {
            val required = SAMPLE_RATE * ENROLLMENT_SECONDS
            require(samples.size >= required) {
                "Нужно записать не менее 3 секунд голоса."
            }
            if (samples.size == required) return samples.copyOf()

            val prefix = DoubleArray(samples.size + 1)
            for (i in samples.indices) {
                val value = samples[i].toDouble()
                prefix[i + 1] = prefix[i] + value * value
            }
            val step = SAMPLE_RATE / 100
            val windowFrames = required / step
            val totalFrames = samples.size / step
            var bestStart = 0
            var bestEnergy = -1.0
            for (frame in 0..(totalFrames - windowFrames)) {
                val start = frame * step
                val end = start + required
                val energy = prefix[end] - prefix[start]
                if (energy > bestEnergy) {
                    bestEnergy = energy
                    bestStart = start
                }
            }
            return samples.copyOfRange(bestStart, bestStart + required)
        }

        private fun createTensor(
            environment: OrtEnvironment,
            values: FloatArray,
            shape: LongArray
        ): OnnxTensor {
            val buffer = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(values)
            buffer.rewind()
            return OnnxTensor.createTensor(environment, buffer, shape)
        }

        private fun readTensor(result: OrtSession.Result, name: String): VoiceLockTensor {
            val tensor = result.get(name).orElse(null) as? OnnxTensor
                ?: error("Модель VoxLock не вернула выход $name.")
            val valuesBuffer = tensor.floatBuffer.duplicate()
            valuesBuffer.rewind()
            val values = FloatArray(valuesBuffer.remaining())
            valuesBuffer.get(values)
            val shape = (tensor.info as TensorInfo).shape.copyOf()
            return VoiceLockTensor(values, shape)
        }
    }

    private val environment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val voiceN: OnnxTensor
    private val voiceK: OnnxTensor
    private val voiceV: OnnxTensor
    private val hShape: LongArray
    private val cShape: LongArray
    private var h: FloatArray
    private var c: FloatArray
    private var inputBuffer: FloatArray? = null
    private var head = FloatArray(0)
    private var overlap = FloatArray(NFFT)
    private var envelope = FloatArray(NFFT)
    private var droppedPadding = 0
    private var inputSamples = 0
    private var outputSamples = 0
    private var closed = false

    init {
        require(modelFile.isFile && modelFile.length() > 1_000_000L) {
            "Файл модели AI-изоляции не найден или повреждён."
        }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads.coerceIn(1, 4))
            setInterOpNumThreads(1)
        }
        session = try {
            environment.createSession(modelFile.absolutePath, options)
        } finally {
            options.close()
        }

        hShape = (session.inputInfo["h"]?.info as? TensorInfo)?.shape?.map { dimension ->
            if (dimension > 0) dimension else 1L
        }?.toLongArray() ?: throw IllegalStateException("Модель VoxLock не содержит состояние h.")
        cShape = (session.inputInfo["c"]?.info as? TensorInfo)?.shape?.map { dimension ->
            if (dimension > 0) dimension else 1L
        }?.toLongArray() ?: throw IllegalStateException("Модель VoxLock не содержит состояние c.")
        val hSize = hShape.fold(1L) { total, dimension -> total * dimension }.toInt()
        val cSize = cShape.fold(1L) { total, dimension -> total * dimension }.toInt()
        h = FloatArray(hSize)
        c = FloatArray(cSize)

        voiceN = createTensor(environment, voiceState.enrollN.values, voiceState.enrollN.shape)
        voiceK = createTensor(environment, voiceState.key.values, voiceState.key.shape)
        voiceV = createTensor(environment, voiceState.value.values, voiceState.value.shape)
    }

    /** Push any number of 16 kHz samples. Output is delayed by the model's short streaming context. */
    @Synchronized
    fun push(samples: FloatArray): FloatArray {
        check(!closed) { "AI-изоляция уже остановлена." }
        if (samples.isEmpty()) return FloatArray(0)
        inputSamples += samples.size

        val current = inputBuffer
        if (current == null) {
            head = concatenate(head, samples)
            if (head.size <= PAD) return FloatArray(0)
            val reflected = FloatArray(PAD) { index -> head[PAD - index] }
            inputBuffer = concatenate(reflected, head)
            droppedPadding = PAD
            head = FloatArray(0)
        } else {
            inputBuffer = concatenate(current, samples)
        }

        val output = runAvailable()
        outputSamples += output.size
        return output
    }

    /** Flushes the last delayed samples at the end of a recording. */
    @Synchronized
    fun flush(): FloatArray {
        check(!closed) { "AI-изоляция уже остановлена." }
        val current = inputBuffer
        if (current == null) {
            resetStream()
            return FloatArray(0)
        }

        val reflectCount = min(PAD, max(0, current.size - 1))
        val reflected = FloatArray(reflectCount) { index ->
            current[current.size - 2 - index]
        }
        val paddedInput = concatenate(current, reflected)
        val frameCount = 1 + max(0, (paddedInput.size - NFFT + HOP - 1) / HOP)
        val requiredLength = (frameCount - 1) * HOP + NFFT
        inputBuffer = paddedInput.copyOf(max(paddedInput.size, requiredLength))

        val ready = runAvailable()
        val tail = FloatArray(NFFT) { index ->
            val divisor = if (envelope[index] > 1e-11f) envelope[index] else 1f
            overlap[index] / divisor * GAIN
        }
        val combined = concatenate(ready, tail)
        val remaining = max(0, inputSamples - outputSamples)
        val output = combined.copyOf(min(remaining, combined.size))
        resetStream()
        return output
    }

    private fun runAvailable(): FloatArray {
        val chunks = ArrayList<FloatArray>()
        while (true) {
            val buffered = inputBuffer ?: break
            if (buffered.size < NFFT) break

            val frameCount = min(
                MAX_FRAMES_PER_RUN,
                1 + (buffered.size - NFFT) / HOP
            )
            val segmentLength = (frameCount - 1) * HOP + NFFT
            val segment = buffered.copyOfRange(0, segmentLength)
            val separatedFrames = runModel(segment, frameCount)

            val extendedLength = NFFT + frameCount * HOP
            val nextOverlap = FloatArray(extendedLength)
            val nextEnvelope = FloatArray(extendedLength)
            overlap.copyInto(nextOverlap)
            envelope.copyInto(nextEnvelope)

            for (frame in 0 until frameCount) {
                val sourceOffset = frame * NFFT
                val targetOffset = frame * HOP
                for (sample in 0 until NFFT) {
                    val target = targetOffset + sample
                    nextOverlap[target] += separatedFrames[sourceOffset + sample]
                    nextEnvelope[target] += WINDOW_SQUARED[sample]
                }
            }

            val completedSamples = frameCount * HOP
            val ready = FloatArray(completedSamples) { index ->
                val divisor = if (nextEnvelope[index] > 1e-11f) nextEnvelope[index] else 1f
                nextOverlap[index] / divisor
            }
            overlap = nextOverlap.copyOfRange(completedSamples, completedSamples + NFFT)
            envelope = nextEnvelope.copyOfRange(completedSamples, completedSamples + NFFT)
            inputBuffer = buffered.copyOfRange(completedSamples, buffered.size)

            val cut = min(droppedPadding, ready.size)
            droppedPadding -= cut
            if (cut < ready.size) {
                chunks.add(FloatArray(ready.size - cut) { index -> ready[index + cut] * GAIN })
            }
        }
        return concatenate(chunks)
    }

    private fun runModel(segment: FloatArray, frameCount: Int): FloatArray {
        val wav = createTensor(environment, segment, longArrayOf(1, segment.size.toLong()))
        val hTensor = createTensor(environment, h, hShape)
        val cTensor = createTensor(environment, c, cShape)
        return try {
            val result = session.run(
                mapOf(
                    "wav" to wav,
                    "enroll_n" to voiceN,
                    "k" to voiceK,
                    "v" to voiceV,
                    "h" to hTensor,
                    "c" to cTensor
                )
            )
            try {
                val frames = readTensor(result, "frames").values
                h = readTensor(result, "h_out").values
                c = readTensor(result, "c_out").values
                check(frames.size == frameCount * NFFT) {
                    "Модель VoxLock вернула неожиданный размер аудиоблока."
                }
                frames
            } finally {
                result.close()
            }
        } finally {
            wav.close()
            hTensor.close()
            cTensor.close()
        }
    }

    private fun resetStream() {
        inputBuffer = null
        head = FloatArray(0)
        overlap = FloatArray(NFFT)
        envelope = FloatArray(NFFT)
        droppedPadding = 0
        inputSamples = 0
        outputSamples = 0
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { voiceN.close() } catch (_: Exception) {}
        try { voiceK.close() } catch (_: Exception) {}
        try { voiceV.close() } catch (_: Exception) {}
        try { session.close() } catch (_: Exception) {}
    }

    private fun concatenate(first: FloatArray, second: FloatArray): FloatArray {
        if (first.isEmpty()) return second.copyOf()
        if (second.isEmpty()) return first.copyOf()
        return FloatArray(first.size + second.size).also {
            first.copyInto(it, 0)
            second.copyInto(it, first.size)
        }
    }

    private fun concatenate(chunks: List<FloatArray>): FloatArray {
        val total = chunks.sumOf { it.size }
        if (total == 0) return FloatArray(0)
        val result = FloatArray(total)
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }
}
