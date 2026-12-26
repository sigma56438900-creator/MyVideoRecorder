package com.myvideorecorder

import java.io.Closeable
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Converts the recorder's 44.1 kHz PCM to VoxLock's 16 kHz stream and back.
 * Uses a streaming windowed-sinc resampler so sample positions and voice quality
 * are preserved across AudioRecord buffer boundaries.
 */
internal class VoiceLockAudioPipeline(
    private val processor: VoiceLockProcessor
) : Closeable {
    private val downsampler = StreamingSincResampler(44_100, VoiceLockProcessor.SAMPLE_RATE)
    private val upsampler = StreamingSincResampler(VoiceLockProcessor.SAMPLE_RATE, 44_100)
    private var closed = false

    @Synchronized
    fun process(input: ShortArray, count: Int): ShortArray {
        check(!closed) { "AI-изоляция уже остановлена." }
        if (count <= 0) return ShortArray(0)
        val normalized = FloatArray(count) { input[it] / 32768f }
        val at16k = downsampler.process(normalized)
        val isolated = processor.push(at16k)
        return toPcm16(upsampler.process(isolated))
    }

    @Synchronized
    fun flush(): ShortArray {
        if (closed) return ShortArray(0)
        val downTail = downsampler.flush()
        val ready = processor.push(downTail)
        val modelTail = processor.flush()
        val first = upsampler.process(ready)
        val second = upsampler.process(modelTail)
        val last = upsampler.flush()
        return toPcm16(concatenate(first, second, last))
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        processor.close()
    }

    private fun toPcm16(samples: FloatArray): ShortArray =
        ShortArray(samples.size) { index ->
            (samples[index].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }

    private fun concatenate(vararg arrays: FloatArray): FloatArray {
        val total = arrays.sumOf { it.size }
        if (total == 0) return FloatArray(0)
        val result = FloatArray(total)
        var offset = 0
        arrays.forEach { array ->
            array.copyInto(result, offset)
            offset += array.size
        }
        return result
    }
}

/** Streaming Kaiser-windowed sinc resampler, ported from VoxLock's published resampler. */
private class StreamingSincResampler(
    sourceRate: Int,
    destinationRate: Int
) {
    companion object {
        private const val ZERO_CROSSINGS = 24
        private const val BETA = 8.0
        private const val ROLLOFF = 0.95
    }

    private val up: Long
    private val down: Long
    private val half: Int
    private val bank: Array<FloatArray>
    private var buffer: FloatArray
    private var bufferAt = 0L
    private var nextOutput = 0L
    private var inputCount = 0L
    private var outputCount = 0L

    init {
        require(sourceRate > 0 && destinationRate > 0)
        val gcd = greatestCommonDivisor(sourceRate, destinationRate)
        up = (destinationRate / gcd).toLong()
        down = (sourceRate / gcd).toLong()
        val band = min(1.0, destinationRate.toDouble() / sourceRate)
        half = ceil(ZERO_CROSSINGS / band).toInt()
        bank = Array(up.toInt()) { phase ->
            val row = FloatArray(2 * half)
            val fraction = phase.toDouble() / up
            var sum = 0.0
            for (index in row.indices) {
                val t = (1 - half + index) - fraction
                val windowPosition = (t / half).coerceIn(-1.0, 1.0)
                val window = besselI0(BETA * sqrt(max(0.0, 1.0 - windowPosition * windowPosition)))
                val sincArgument = ROLLOFF * band * t
                val sinc = if (kotlin.math.abs(sincArgument) < 1e-12) {
                    1.0
                } else {
                    kotlin.math.sin(Math.PI * sincArgument) / (Math.PI * sincArgument)
                }
                val value = sinc * window
                row[index] = value.toFloat()
                sum += value
            }
            if (kotlin.math.abs(sum) > 1e-12) {
                for (index in row.indices) row[index] = (row[index] / sum).toFloat()
            }
            row
        }
        buffer = FloatArray(half - 1)
        bufferAt = 1L - half
    }

    @Synchronized
    fun process(input: FloatArray): FloatArray {
        if (input.isEmpty()) return FloatArray(0)
        inputCount += input.size
        return processInternal(input).also { outputCount += it.size }
    }

    @Synchronized
    fun flush(): FloatArray {
        if (inputCount == 0L) return FloatArray(0)
        val held = processInternal(FloatArray(half))
        val expected = ceil(inputCount.toDouble() * up / down).toLong()
        val remaining = max(0L, expected - outputCount).toInt()
        val output = held.copyOf(min(remaining, held.size))
        outputCount += output.size
        return output
    }

    private fun processInternal(input: FloatArray): FloatArray {
        val combined = FloatArray(buffer.size + input.size)
        buffer.copyInto(combined)
        input.copyInto(combined, buffer.size)
        buffer = combined

        val readyInputPosition = bufferAt + buffer.size - half
        val stop = max(nextOutput, ceilDivide(readyInputPosition * up, down))
        val count = max(0L, stop - nextOutput).toInt()
        val output = FloatArray(count)

        for (index in 0 until count) {
            val outputIndex = nextOutput + index
            val sourcePosition = outputIndex * down
            val phase = (sourcePosition % up).toInt()
            val first = (sourcePosition / up + 1L - half - bufferAt).toInt()
            val coefficients = bank[phase]
            var sum = 0.0
            for (tap in coefficients.indices) {
                sum += buffer[first + tap] * coefficients[tap]
            }
            output[index] = sum.toFloat()
        }

        nextOutput = stop
        val drop = Math.floorDiv(stop * down, up) + 1L - half - bufferAt
        val safeDrop = drop.coerceIn(0L, buffer.size.toLong()).toInt()
        buffer = buffer.copyOfRange(safeDrop, buffer.size)
        bufferAt += safeDrop
        return output
    }

    private fun ceilDivide(value: Long, divisor: Long): Long =
        -Math.floorDiv(-value, divisor)

    private fun greatestCommonDivisor(first: Int, second: Int): Int {
        var a = first
        var b = second
        while (b != 0) {
            val next = a % b
            a = b
            b = next
        }
        return a
    }

    private fun besselI0(value: Double): Double {
        val quarter = value * value / 4.0
        var term = 1.0
        var sum = 1.0
        var index = 1
        while (index < 50) {
            term *= quarter / (index.toDouble() * index)
            sum += term
            if (term < sum * 1e-12) break
            index++
        }
        return sum
    }
}
