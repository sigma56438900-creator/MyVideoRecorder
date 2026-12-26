package com.myvideorecorder

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

internal data class VoiceLockModelFiles(
    val separator: File,
    val enrollment: File
)

internal object VoiceLockModels {
    fun ensureFiles(context: Context): VoiceLockModelFiles {
        val directory = File(context.filesDir, "voice_lock_models").apply { mkdirs() }
        val separator = copyAssetIfNeeded(
            context,
            "voice_lock/chunk_int8.ort",
            File(directory, "chunk_int8.ort")
        )
        val enrollment = ensureEnrollmentModel(context)
        return VoiceLockModelFiles(separator, enrollment)
    }

    fun ensureEnrollmentModel(context: Context): File {
        val directory = File(context.filesDir, "voice_lock_models").apply { mkdirs() }
        return copyAssetIfNeeded(
            context,
            "voice_lock/enroll_fp16.onnx",
            File(directory, "enroll_fp16.onnx")
        )
    }

    private fun copyAssetIfNeeded(context: Context, assetName: String, destination: File): File {
        if (destination.exists() && destination.length() > 1_000_000L) return destination
        val temporary = File(destination.parentFile, destination.name + ".tmp")
        context.assets.open(assetName).use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        check(temporary.length() > 1_000_000L) { "Файл AI-модели неполный или повреждён." }
        if (destination.exists()) destination.delete()
        check(temporary.renameTo(destination)) { "Не удалось сохранить AI-модель." }
        return destination
    }
}

internal object VoiceLockEmbeddingStore {
    private const val KEY = "voice_lock_state"

    fun save(context: Context, state: VoiceLockState) {
        val bytes = ByteArrayOutputStream().use { byteStream ->
            DataOutputStream(byteStream).use { output ->
                output.writeInt(3)
                writeTensor(output, state.enrollN)
                writeTensor(output, state.key)
                writeTensor(output, state.value)
            }
            byteStream.toByteArray()
        }
        context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, Base64.encodeToString(bytes, Base64.NO_WRAP))
            .apply()
    }

    fun load(context: Context): VoiceLockState? {
        val encoded = context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return null
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            DataInputStream(ByteArrayInputStream(raw)).use { input ->
                require(input.readInt() == 3)
                val state = VoiceLockState(
                    readTensor(input),
                    readTensor(input),
                    readTensor(input)
                )
                require(input.available() == 0)
                state
            }
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)
            .edit()
            .remove(KEY)
            .putBoolean("voice_lock_enabled", false)
            .apply()
    }

    fun isEnrolled(context: Context): Boolean = load(context) != null

    private fun writeTensor(output: DataOutputStream, tensor: VoiceLockTensor) {
        output.writeInt(tensor.shape.size)
        tensor.shape.forEach(output::writeLong)
        output.writeInt(tensor.values.size)
        tensor.values.forEach(output::writeFloat)
    }

    private fun readTensor(input: DataInputStream): VoiceLockTensor {
        val rank = input.readInt()
        require(rank in 1..8)
        val shape = LongArray(rank) { input.readLong() }
        val valueCount = input.readInt()
        require(valueCount in 1..200_000)
        val expected = shape.fold(1L) { total, dimension -> total * dimension }
        require(expected == valueCount.toLong())
        val values = FloatArray(valueCount) { input.readFloat() }
        return VoiceLockTensor(values, shape)
    }
}

/**
 * Records a short reference locally and converts it to VoxLock's speaker state.
 * Only the derived state is stored; the raw microphone buffer is discarded.
 */
internal object VoiceLockEnrollment {
    fun recordAndEmbed(context: Context, enrollmentModel: File): VoiceLockState {
        val sampleCount = VoiceLockProcessor.SAMPLE_RATE * VoiceLockProcessor.ENROLLMENT_RECORD_SECONDS
        val minBuffer = AudioRecord.getMinBufferSize(
            VoiceLockProcessor.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBuffer > 0) { "Микрофон не поддерживает запись образца." }

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            VoiceLockProcessor.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, 8192)
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            "Не удалось включить микрофон."
        }

        val samples = ShortArray(sampleCount)
        var filled = 0
        try {
            recorder.startRecording()
            while (filled < samples.size) {
                val count = recorder.read(
                    samples,
                    filled,
                    samples.size - filled,
                    AudioRecord.READ_BLOCKING
                )
                if (count < 0) error("Ошибка чтения микрофона: $count")
                if (count > 0) filled += count
            }
            return VoiceLockProcessor.createVoiceState(enrollmentModel, samples)
        } finally {
            try { recorder.stop() } catch (_: Exception) { }
            recorder.release()
            samples.fill(0)
        }
    }
}
