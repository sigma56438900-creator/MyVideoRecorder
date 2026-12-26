package com.myvideorecorder

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class VoiceLockModelFiles(
    val separator: File,
    val speakerEncoder: File
)

internal object VoiceLockModels {
    fun ensureFiles(context: Context): VoiceLockModelFiles {
        val directory = File(context.filesDir, "voice_lock_models").apply { mkdirs() }
        val separator = copyAssetIfNeeded(
            context,
            "voice_lock/tse_16k_model_int8.onnx",
            File(directory, "tse_16k_model_int8.onnx")
        )
        return VoiceLockModelFiles(separator, ensureSpeakerEncoder(context))
    }

    fun ensureSpeakerEncoder(context: Context): File {
        val directory = File(context.filesDir, "voice_lock_models").apply { mkdirs() }
        return copyAssetIfNeeded(
            context,
            "voice_lock/campp_192.onnx",
            File(directory, "campp_192.onnx")
        )
    }

    private fun copyAssetIfNeeded(context: Context, assetName: String, destination: File): File {
        if (destination.exists() && destination.length() > 0L) return destination
        val temporary = File(destination.parentFile, destination.name + ".tmp")
        context.assets.open(assetName).use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        check(temporary.length() > 0L) { "Не удалось подготовить AI-модель" }
        if (destination.exists()) destination.delete()
        check(temporary.renameTo(destination)) { "Не удалось сохранить AI-модель" }
        return destination
    }
}

internal object VoiceLockEmbeddingStore {
    private const val KEY = "voice_lock_embedding"
    private const val EMBEDDING_SIZE = 192

    fun save(context: Context, embedding: FloatArray) {
        require(embedding.size == EMBEDDING_SIZE)
        val bytes = ByteBuffer.allocate(EMBEDDING_SIZE * 4).order(ByteOrder.LITTLE_ENDIAN)
        embedding.forEach(bytes::putFloat)
        context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, Base64.encodeToString(bytes.array(), Base64.NO_WRAP))
            .apply()
    }

    fun load(context: Context): FloatArray? {
        val encoded = context.getSharedPreferences("recorder_settings", Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return null
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size != EMBEDDING_SIZE * 4) return null
            val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(EMBEDDING_SIZE) { buffer.float }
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
}

/**
 * Records a short reference locally and converts it to a speaker embedding.
 * The raw PCM buffer is discarded after the embedding is created.
 */
internal object VoiceLockEnrollment {
    fun recordAndEmbed(context: Context, encoderFile: File): FloatArray {
        val sampleCount = VoiceLockProcessor.SAMPLE_RATE * VoiceLockProcessor.ENROLLMENT_SECONDS
        val minBuffer = AudioRecord.getMinBufferSize(
            VoiceLockProcessor.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        check(minBuffer > 0) { "Микрофон не поддерживает запись образца" }

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            VoiceLockProcessor.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, 8192)
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            "Не удалось включить микрофон"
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
        } finally {
            try { recorder.stop() } catch (_: Exception) { }
            recorder.release()
        }

        return try {
            VoiceLockProcessor.createEmbedding(encoderFile, samples)
        } finally {
            samples.fill(0)
        }
    }
}
