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
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Speaker-conditioned, offline Voice Lock inference.
 *
 * The model and CAM++ encoder are loaded from app-private files. The speaker
 * embedding is held only in this instance's memory; callers own its storage.
 * Input/output audio is mono PCM at 16 kHz, in normalized Float samples.
 */
internal class VoiceLockProcessor(
    modelFile: File,
    private val embedding: FloatArray,
    threads: Int = 4
) : Closeable {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val HOP = 160
        const val ENROLLMENT_SECONDS = 5
        private const val N_FFT = 640
        private const val N_BINS = 321
        private const val PAD_LEFT = N_FFT - HOP
        private const val LOOKAHEAD = 2
        private const val EMBEDDING_SIZE = 192

        /**
         * Creates a CAM++ speaker embedding from a clean 16 kHz mono sample.
         * The caller should record the sample locally and discard the PCM after
         * this method returns. No network access is used.
         */
        fun createEmbedding(encoderFile: File, pcm16: ShortArray): FloatArray {
            require(pcm16.size >= SAMPLE_RATE * 2) { "Нужно записать голос не менее двух секунд" }
            val samples = FloatArray(pcm16.size) { pcm16[it] / 32768.0f }
            val features = computeFbank80(samples)
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setInterOpNumThreads(1)
            }
            env.createSession(encoderFile.absolutePath, options).use { encoder ->
                val inputName = encoder.inputNames.first()
                val featureBuffer = directFloatBuffer(features.size).apply {
                    put(features)
                    position(0)
                }
                OnnxTensor.createTensor(
                    env,
                    featureBuffer,
                    longArrayOf(1L, (features.size / 80).toLong(), 80L)
                ).use { input ->
                    encoder.run(mapOf(inputName to input)).use { result ->
                        val output = result[0] as OnnxTensor
                        val values = output.floatBuffer
                        val vector = FloatArray(EMBEDDING_SIZE)
                        values.position(0)
                        values.get(vector)
                        var normSq = 0.0
                        for (v in vector) normSq += v.toDouble() * v.toDouble()
                        val norm = sqrt(normSq).toFloat().coerceAtLeast(1e-8f)
                        for (i in vector.indices) vector[i] /= norm
                        return vector
                    }
                }
            }
        }

        private fun computeFbank80(samples: FloatArray): FloatArray {
            val winLength = 400
            val frameHop = 160
            val fftSize = 512
            val bins = fftSize / 2 + 1
            val melCount = 80
            val frameCount = max(1, (samples.size - winLength) / frameHop + 1)
            val window = DoubleArray(winLength) { i ->
                val h = 0.5 - 0.5 * cos(2.0 * PI * i / (winLength - 1))
                h.pow(0.85)
            }
            val fft = Radix2Fft(fftSize)
            val re = DoubleArray(fftSize)
            val im = DoubleArray(fftSize)
            val frame = DoubleArray(winLength)
            val power = DoubleArray(bins)
            val melLow = hzToMel(20.0)
            val melHigh = hzToMel(8_000.0)
            val edges = DoubleArray(melCount + 2) { melLow + (melHigh - melLow) * it / (melCount + 1) }
            val filters = Array(melCount) { m ->
                DoubleArray(bins) { k ->
                    val mel = hzToMel(k * SAMPLE_RATE.toDouble() / fftSize)
                    val up = (mel - edges[m]) / (edges[m + 1] - edges[m])
                    val down = (edges[m + 2] - mel) / (edges[m + 2] - edges[m + 1])
                    max(0.0, min(up, down))
                }
            }
            val features = FloatArray(frameCount * melCount)
            val means = DoubleArray(melCount)
            val eps = 1.1920928955078125e-7

            for (f in 0 until frameCount) {
                val start = f * frameHop
                var dc = 0.0
                for (i in 0 until winLength) {
                    val sample = if (start + i < samples.size) samples[start + i].toDouble() else 0.0
                    frame[i] = sample
                    dc += sample
                }
                dc /= winLength
                for (i in 0 until winLength) frame[i] -= dc

                re.fill(0.0)
                im.fill(0.0)
                re[0] = (frame[0] - 0.97 * frame[0]) * window[0]
                for (i in 1 until winLength) {
                    re[i] = (frame[i] - 0.97 * frame[i - 1]) * window[i]
                }
                fft.transform(re, im, inverse = false)
                for (k in 0 until bins) power[k] = re[k] * re[k] + im[k] * im[k]

                val row = f * melCount
                for (m in 0 until melCount) {
                    var energy = 0.0
                    for (k in 0 until bins) energy += power[k] * filters[m][k]
                    val value = ln(max(energy, eps)).toFloat()
                    features[row + m] = value
                    means[m] += value
                }
            }

            for (m in 0 until melCount) means[m] /= frameCount
            for (f in 0 until frameCount) {
                val row = f * melCount
                for (m in 0 until melCount) features[row + m] -= means[m].toFloat()
            }
            return features
        }

        private fun hzToMel(hz: Double) = 1127.0 * ln(1.0 + hz / 700.0)

        private fun directFloatBuffer(size: Int): FloatBuffer =
            ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputSlots = LinkedHashMap<String, InputSlot>()
    private val outputNames: List<String>
    private val nLayers: Int
    private val nAttn: Int
    private val convShape: IntArray
    private val ssmShape: IntArray
    private val kShapes: List<IntArray>
    private val vShapes: List<IntArray>
    private val valShapes: List<IntArray>
    private val convStates: Array<FloatArray>
    private val ssmStates: Array<FloatArray>
    private val keyStates: Array<FloatArray>
    private val valueStates: Array<FloatArray>
    private val validStates: Array<FloatArray>
    private val slots: IntArray
    private val fft = Fft640()
    private val window = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2.0 * PI * it / N_FFT)).toFloat() }
    private val inverseEnvelope = FloatArray(HOP)
    private val fftReal = DoubleArray(N_FFT)
    private val fftImag = DoubleArray(N_FFT)
    private val complexInput = FloatArray(N_BINS * 2)
    private val complexApply = FloatArray(N_BINS * 2)
    private val ropeCos: FloatArray
    private val ropeSin: FloatArray
    private val invFreq: DoubleArray
    private val convHistory = FloatArray(PAD_LEFT)
    private val overlapAdd = FloatArray(N_FFT)
    private val rawFifo = FloatArray(PAD_LEFT + (1 + LOOKAHEAD) * HOP)
    private val rawAligned = FloatArray(HOP)
    private val zeroSpectrum = FloatArray(N_BINS * 2)
    private val spectrumFifo = ArrayDeque<FloatArray>()
    private val embeddingNormalized = FloatArray(EMBEDDING_SIZE)
    private var framePosition = 0L
    private var closed = false

    private class InputSlot(
        val tensor: OnnxTensor,
        val buffer: FloatBuffer,
        val count: Int
    ) {
        fun write(values: FloatArray) {
            buffer.clear()
            val n = min(count, values.size)
            buffer.put(values, 0, n)
            if (n < count) repeat(count - n) { buffer.put(0f) }
            buffer.position(0)
        }
    }

    init {
        require(embedding.size == EMBEDDING_SIZE) { "Некорректный образец голоса" }
        var normSq = 0.0
        for (v in embedding) normSq += v.toDouble() * v.toDouble()
        val norm = sqrt(normSq).toFloat().coerceAtLeast(1e-8f)
        for (i in embedding.indices) embeddingNormalized[i] = embedding[i] / norm

        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
        }
        session = env.createSession(modelFile.absolutePath, options)
        outputNames = session.outputNames.toList()
        val inputInfo = session.inputInfo
        val names = inputInfo.keys
        nLayers = names.count { it.startsWith("ssm_") }
        nAttn = names.count { it.startsWith("k_cache_") }
        require(nLayers > 0) { "Модель Voice Lock не содержит состояния SSM" }

        fun shape(name: String): IntArray {
            val info = inputInfo[name]?.info as? TensorInfo
                ?: error("В модели отсутствует вход $name")
            val dims = info.shape
            require(dims.all { it > 0L }) { "Неподдерживаемая форма входа $name" }
            return dims.map { it.toInt() }.toIntArray()
        }
        convShape = shape("conv_0")
        ssmShape = shape("ssm_0")
        kShapes = (0 until nAttn).map { shape("k_cache_$it") }
        vShapes = (0 until nAttn).map { shape("v_cache_$it") }
        valShapes = (0 until nAttn).map { shape("kv_valid_$it") }
        val halfHd = shape("rope_cos").last()
        ropeCos = FloatArray(halfHd)
        ropeSin = FloatArray(halfHd)
        invFreq = DoubleArray(halfHd) { 10_000.0.pow(-it.toDouble() / halfHd) }

        convStates = Array(nLayers) { FloatArray(product(convShape)) }
        ssmStates = Array(nLayers) { FloatArray(product(ssmShape)) }
        keyStates = Array(nAttn) { FloatArray(product(kShapes[it])) }
        valueStates = Array(nAttn) { FloatArray(product(vShapes[it])) }
        validStates = Array(nAttn) { FloatArray(product(valShapes[it])) }
        slots = IntArray(nAttn)

        for (i in 0 until HOP) {
            var sum = 0.0
            var k = i
            while (k < N_FFT) {
                val w = window[k].toDouble()
                sum += w * w
                k += HOP
            }
            inverseEnvelope[i] = (1.0 / max(sum, 1e-12)).toFloat()
        }

        for ((name, node) in inputInfo) {
            val info = node.info as TensorInfo
            val dims = info.shape
            require(dims.all { it > 0L }) { "Неподдерживаемая форма входа $name" }
            val count = product(dims.map { it.toInt() }.toIntArray())
            val buffer = directFloatBuffer(count)
            val tensor = OnnxTensor.createTensor(env, buffer, dims)
            inputSlots[name] = InputSlot(tensor, buffer, count)
        }
        reset()
    }

    private fun product(values: IntArray): Int = values.fold(1) { a, b -> a * b }

    private fun writeInput(name: String, values: FloatArray) {
        inputSlots[name]?.write(values) ?: error("В модели отсутствует вход $name")
    }

    /**
     * Process one 10 ms frame. The model's causal look-ahead is preserved.
     * The first frames are intentionally quiet while the stream state warms up.
     */
    @Synchronized
    fun processFrame(frame: FloatArray): FloatArray {
        check(!closed) { "Voice Lock уже закрыт" }
        require(frame.size == HOP) { "Ожидается аудиофрагмент длиной 10 мс" }

        for (i in 0 until PAD_LEFT) {
            fftReal[i] = convHistory[i] * window[i]
            fftImag[i] = 0.0
        }
        for (i in 0 until HOP) {
            fftReal[PAD_LEFT + i] = frame[i] * window[PAD_LEFT + i]
            fftImag[PAD_LEFT + i] = 0.0
        }
        convHistory.copyInto(convHistory, 0, HOP, PAD_LEFT)
        frame.copyInto(convHistory, PAD_LEFT - HOP)

        fft.transform(fftReal, fftImag, inverse = false)
        val currentSpectrum = FloatArray(N_BINS * 2)
        for (b in 0 until N_BINS) {
            currentSpectrum[2 * b] = fftReal[b].toFloat()
            currentSpectrum[2 * b + 1] = fftImag[b].toFloat()
        }
        currentSpectrum.copyInto(complexInput)

        rawFifo.copyInto(rawFifo, 0, HOP, rawFifo.size)
        frame.copyInto(rawFifo, rawFifo.size - HOP)
        rawFifo.copyInto(rawAligned, 0, 0, HOP)

        spectrumFifo.addLast(currentSpectrum)
        val emit = spectrumFifo.size > LOOKAHEAD
        if (emit) {
            spectrumFifo.removeFirst().copyInto(complexApply)
        } else {
            zeroSpectrum.copyInto(complexApply)
        }

        val twoPi = 2.0 * PI
        for (i in invFreq.indices) {
            val angle = (framePosition * invFreq[i]) % twoPi
            ropeCos[i] = cos(angle).toFloat()
            ropeSin[i] = sin(angle).toFloat()
        }
        framePosition += 1L

        writeInput("x_in_ri", complexInput)
        writeInput("x_apply_ri", complexApply)
        writeInput("rope_cos", ropeCos)
        writeInput("rope_sin", ropeSin)
        writeInput("e_spk", embeddingNormalized)
        writeInput("mode", floatArrayOf(1f))
        for (i in 0 until nLayers) {
            writeInput("conv_$i", convStates[i])
            writeInput("ssm_$i", ssmStates[i])
        }
        for (i in 0 until nAttn) {
            writeInput("k_cache_$i", keyStates[i])
            writeInput("v_cache_$i", valueStates[i])
            writeInput("kv_valid_$i", validStates[i])
        }

        val feeds = inputSlots.mapValues { it.value.tensor }
        session.run(feeds).use { result ->
            val delta = readOutput(result, outputNames.first())
            val tsadName = outputNames.firstOrNull { it.contains("tsad", ignoreCase = true) }
            val stateOffset = if (tsadName != null && outputNames.getOrNull(1) == tsadName) 2 else 1

            for (i in 0 until nLayers) {
                val current = readOutput(result, outputNames[stateOffset + i])
                val channels = convShape[0] * convShape[1]
                val kernel = convShape[2]
                for (channel in 0 until channels) {
                    val base = channel * kernel
                    for (p in 0 until kernel - 1) convStates[i][base + p] = convStates[i][base + p + 1]
                    convStates[i][base + kernel - 1] = current[channel]
                }
                readOutput(result, outputNames[stateOffset + nLayers + i]).copyInto(ssmStates[i])
            }

            val kvBase = stateOffset + 2 * nLayers
            for (j in 0 until nAttn) {
                val kCurrent = readOutput(result, outputNames[kvBase + 2 * j])
                val vCurrent = readOutput(result, outputNames[kvBase + 2 * j + 1])
                val shape = kShapes[j]
                val groups = shape[0] * shape[1]
                val windowSize = shape[2]
                val headSize = shape[3]
                val slot = slots[j]
                for (group in 0 until groups) {
                    val dst = (group * windowSize + slot) * headSize
                    val src = group * headSize
                    kCurrent.copyInto(keyStates[j], dst, src, src + headSize)
                    vCurrent.copyInto(valueStates[j], dst, src, src + headSize)
                }
                validStates[j][slot] = 1f
                slots[j] = (slot + 1) % windowSize
            }

            if (!emit) return FloatArray(HOP)

            fftReal[0] = delta[0].toDouble()
            fftImag[0] = 0.0
            fftReal[N_FFT / 2] = delta[(N_BINS - 1) * 2].toDouble()
            fftImag[N_FFT / 2] = 0.0
            for (b in 1 until N_FFT / 2) {
                val re = delta[2 * b].toDouble()
                val im = delta[2 * b + 1].toDouble()
                fftReal[b] = re
                fftImag[b] = im
                fftReal[N_FFT - b] = re
                fftImag[N_FFT - b] = -im
            }
            fft.transform(fftReal, fftImag, inverse = true)
            for (i in 0 until N_FFT) overlapAdd[i] += fftReal[i].toFloat() * window[i]
            val output = FloatArray(HOP)
            for (i in 0 until HOP) {
                val value = rawAligned[i] + overlapAdd[i] * inverseEnvelope[i]
                output[i] = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
            }
            overlapAdd.copyInto(overlapAdd, 0, HOP, N_FFT)
            overlapAdd.fill(0f, N_FFT - HOP)
            output
        }
    }

    @Synchronized
    fun reset() {
        convHistory.fill(0f)
        overlapAdd.fill(0f)
        rawFifo.fill(0f)
        convStates.forEach { it.fill(0f) }
        ssmStates.forEach { it.fill(0f) }
        keyStates.forEach { it.fill(0f) }
        valueStates.forEach { it.fill(0f) }
        validStates.forEach { it.fill(0f) }
        slots.fill(0)
        spectrumFifo.clear()
        framePosition = 0L
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            embeddingNormalized.fill(0f)
            inputSlots.values.forEach { it.tensor.close() }
            inputSlots.clear()
            session.close()
        }
    }

    private fun readOutput(result: OrtSession.Result, name: String): FloatArray {
        val tensor = result.get(name).orElseThrow() as OnnxTensor
        val buffer = tensor.floatBuffer
        val values = FloatArray(buffer.remaining())
        buffer.get(values)
        return values
    }

    private class Fft640 {
        private val fft128 = Radix2Fft(128)
        private val real = Array(5) { DoubleArray(128) }
        private val imag = Array(5) { DoubleArray(128) }
        private val cosTable = DoubleArray(N_FFT) { cos(-2.0 * PI * it / N_FFT) }
        private val sinTable = DoubleArray(N_FFT) { sin(-2.0 * PI * it / N_FFT) }

        fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            for (r in 0 until 5) {
                for (m in 0 until 128) {
                    real[r][m] = re[5 * m + r]
                    imag[r][m] = im[5 * m + r]
                }
                fft128.transform(real[r], imag[r], inverse)
            }
            for (k in 0 until N_FFT) {
                val j = k and 127
                var a = real[0][j]
                var b = imag[0][j]
                for (r in 1 until 5) {
                    val index = (k * r) % N_FFT
                    val wr = cosTable[index]
                    val wi = if (inverse) -sinTable[index] else sinTable[index]
                    a += wr * real[r][j] - wi * imag[r][j]
                    b += wi * real[r][j] + wr * imag[r][j]
                }
                re[k] = if (inverse) a / 5.0 else a
                im[k] = if (inverse) b / 5.0 else b
            }
        }
    }

    private class Radix2Fft(private val size: Int) {
        private val reverse = IntArray(size)
        private val cosTable = DoubleArray(size / 2)
        private val sinTable = DoubleArray(size / 2)

        init {
            require(size > 0 && size and (size - 1) == 0)
            for (i in 0 until size) reverse[i] = (reverse[i ushr 1] ushr 1) or ((i and 1) * (size ushr 1))
            for (i in 0 until size / 2) {
                cosTable[i] = cos(-2.0 * PI * i / size)
                sinTable[i] = sin(-2.0 * PI * i / size)
            }
        }

        fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
            for (i in 0 until size) {
                val j = reverse[i]
                if (j > i) {
                    val tr = re[i]
                    val ti = im[i]
                    re[i] = re[j]
                    im[i] = im[j]
                    re[j] = tr
                    im[j] = ti
                }
            }
            var block = 2
            while (block <= size) {
                val half = block / 2
                val step = size / block
                var base = 0
                while (base < size) {
                    for (k in 0 until half) {
                        val index = k * step
                        val wr = cosTable[index]
                        val wi = if (inverse) -sinTable[index] else sinTable[index]
                        val a = base + k
                        val b = a + half
                        val vr = re[b] * wr - im[b] * wi
                        val vi = re[b] * wi + im[b] * wr
                        re[b] = re[a] - vr
                        im[b] = im[a] - vi
                        re[a] += vr
                        im[a] += vi
                    }
                    base += block
                }
                block = block shl 1
            }
            if (inverse) {
                for (i in 0 until size) {
                    re[i] /= size
                    im[i] /= size
                }
            }
        }
    }
}
