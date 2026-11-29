package com.donglq.sleepmonitor

import android.content.Context
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

object YamnetAnalyzer {
    data class Suggestion(val title: String, val confidence: Float)

    private const val SAMPLE_RATE = 16_000
    private const val WINDOW_SAMPLES = 15_600
    private const val HOP_SAMPLES = 7_800

    fun analyze(context: Context, wavFile: File): Suggestion {
        val samples = readPcmWav(wavFile)
        require(samples.isNotEmpty()) { "Clip không có dữ liệu âm thanh" }
        val learnedMatch = matchAlarmFingerprint(context, samples)
        if (learnedMatch != null && learnedMatch >= 0.985f) {
            return Suggestion("Chuông báo thức (mẫu cá nhân)", learnedMatch)
        }
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("yamnet.tflite")
            .build()
        val options = AudioClassifier.AudioClassifierOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.AUDIO_CLIPS)
            .setMaxResults(521)
            .build()
        val classifier = AudioClassifier.createFromOptions(context, options)
        try {
            val format = AudioData.AudioDataFormat.builder()
                .setNumOfChannels(1)
                .setSampleRate(SAMPLE_RATE.toFloat())
                .build()
            val audioData = AudioData.create(format, WINDOW_SAMPLES)
            run {
                val totals = mutableMapOf<String, Float>()
                val counts = mutableMapOf<String, Int>()
                var start = 0
                while (start < samples.size) {
                    val window = FloatArray(WINDOW_SAMPLES)
                    val length = min(WINDOW_SAMPLES, samples.size - start)
                    System.arraycopy(samples, start, window, 0, length)
                    audioData.load(window)
                    val result = classifier.classify(audioData)
                    result.classificationResults().forEach { classificationResult ->
                        classificationResult.classifications().firstOrNull()?.categories()?.forEach { category ->
                            val name = category.categoryName()
                            if (name.isNotBlank()) {
                                totals[name] = (totals[name] ?: 0f) + category.score()
                                counts[name] = (counts[name] ?: 0) + 1
                            }
                        }
                    }
                    if (start + WINDOW_SAMPLES >= samples.size) break
                    start += HOP_SAMPLES
                }
                val ranked = totals.map { (name, total) ->
                    name to (total / max(1, counts[name] ?: 1))
                }.sortedByDescending { it.second }
                val candidates = ranked.mapNotNull { (name, score) ->
                    val normalized = name.lowercase()
                    val title = when {
                        "snoring" in normalized || "snore" in normalized -> "Ngáy"
                        "cough" in normalized -> "Ho"
                        "speech" in normalized || "conversation" in normalized -> "Tiếng nói (cần xác nhận nói mơ)"
                        "alarm" in normalized || "siren" in normalized -> "Chuông báo thức"
                        "music" in normalized -> "Nhạc"
                        else -> null
                    }
                    if (title == null) null else title to score
                }
                val best = candidates.maxByOrNull { it.second }
                // Keep a recognized class (especially Music) even when confidence is low.
                // Low confidence should be shown to the user, not silently reclassified as Other.
                if (best != null) {
                    return Suggestion(best.first, best.second.coerceIn(0f, 1f))
                }
                val fallback = ranked.firstOrNull()
                val fallbackName = fallback?.first.orEmpty()
                val fallbackNormalized = fallbackName.lowercase()
                val knownFallback = when {
                    "music" in fallbackNormalized || "musical" in fallbackNormalized -> "Nhạc"
                    "snoring" in fallbackNormalized || "snore" in fallbackNormalized -> "Ngáy"
                    "cough" in fallbackNormalized -> "Ho"
                    "speech" in fallbackNormalized || "conversation" in fallbackNormalized -> "Tiếng nói (cần xác nhận nói mơ)"
                    "alarm" in fallbackNormalized || "siren" in fallbackNormalized -> "Chuông báo thức"
                    else -> null
                }
                return Suggestion(
                    knownFallback ?: if (fallback == null) "Chưa rõ" else "Âm thanh khác: $fallbackName",
                    fallback?.second ?: 0f
                )
            }
        } finally {
            classifier.close()
        }
    }

    fun learnAlarm(context: Context, wavFile: File): Boolean {
        return try {
            val samples = readPcmWav(wavFile)
            val signature = alarmFingerprint(samples)
            if (signature.isEmpty()) return false
            context.getSharedPreferences(SleepMonitorService.PREFS, Context.MODE_PRIVATE)
                .edit().putString("learned_alarm_fingerprint", signature.joinToString(",")).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun matchAlarmFingerprint(context: Context, samples: FloatArray): Float? {
        val saved = context.getSharedPreferences(SleepMonitorService.PREFS, Context.MODE_PRIVATE)
            .getString("learned_alarm_fingerprint", null) ?: return null
        val reference = saved.split(",").mapNotNull { it.toFloatOrNull() }.toFloatArray()
        val candidate = alarmFingerprint(samples)
        if (reference.size != candidate.size || reference.isEmpty()) return null
        var dot = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in reference.indices) {
            dot += reference[i] * candidate[i]
            aa += reference[i] * reference[i]
            bb += candidate[i] * candidate[i]
        }
        if (aa <= 0.0 || bb <= 0.0) return null
        return (dot / kotlin.math.sqrt(aa * bb)).toFloat().coerceIn(0f, 1f)
    }

    // Relative RMS envelope fingerprint: lightweight local matching, not a trained classifier.
    private fun alarmFingerprint(samples: FloatArray): FloatArray {
        if (samples.size < 1600) return FloatArray(0)
        val bins = 48
        val output = FloatArray(bins)
        for (bin in 0 until bins) {
            val start = bin * samples.size / bins
            val end = ((bin + 1) * samples.size / bins).coerceAtLeast(start + 1)
            var sum = 0.0
            for (i in start until end) {
                val value = samples[i].toDouble()
                sum += value * value
            }
            output[bin] = kotlin.math.sqrt(sum / (end - start)).toFloat()
        }
        val mean = output.average().toFloat().coerceAtLeast(1e-6f)
        for (i in output.indices) output[i] = (output[i] / mean).coerceIn(0f, 4f)
        val norm = kotlin.math.sqrt(output.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f)
        for (i in output.indices) output[i] /= norm
        return output
    }

    private fun readPcmWav(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size > 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "Tệp WAV không hợp lệ" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var dataOffset = -1
        var dataLength = 0
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        while (offset + 8 <= bytes.size) {
            val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buffer.getInt(offset + 4).coerceAtLeast(0)
            val chunkData = offset + 8
            if (chunkData + chunkSize > bytes.size) break
            when (chunkId) {
                "fmt " -> {
                    audioFormat = buffer.getShort(chunkData).toInt() and 0xffff
                    channels = buffer.getShort(chunkData + 2).toInt() and 0xffff
                    sampleRate = buffer.getInt(chunkData + 4)
                    bitsPerSample = buffer.getShort(chunkData + 14).toInt() and 0xffff
                }
                "data" -> {
                    dataOffset = chunkData
                    dataLength = chunkSize
                    break
                }
            }
            offset = chunkData + chunkSize + (chunkSize and 1)
        }
        require(audioFormat == 1 && channels == 1 && bitsPerSample == 16 &&
            sampleRate == SAMPLE_RATE && dataOffset >= 0) {
            "Chỉ hỗ trợ WAV PCM 16-bit mono 16 kHz"
        }
        val output = FloatArray(dataLength / 2)
        for (i in output.indices) output[i] = buffer.getShort(dataOffset + i * 2) / 32768f
        return output
    }
}