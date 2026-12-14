package com.example.compilationmaker

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Names for Media3 1.9.3 ExportResult conversion and trim-optimization ints.
 * The library exposes those results as raw ints. Reports keep the int and add the name.
 */
@OptIn(UnstableApi::class)
internal object ExportTelemetry {
    fun conversionName(value: Int?): String = when (value) {
        null -> "unknown"
        ExportResult.CONVERSION_PROCESS_NA -> "na"
        ExportResult.CONVERSION_PROCESS_TRANSCODED -> "transcoded"
        ExportResult.CONVERSION_PROCESS_TRANSMUXED -> "transmuxed"
        ExportResult.CONVERSION_PROCESS_TRANSMUXED_AND_TRANSCODED -> "transmuxed_and_transcoded"
        else -> "unknown_$value"
    }

    fun optimizationName(value: Int?): String = when (value) {
        null -> "unknown"
        ExportResult.OPTIMIZATION_NONE -> "none"
        ExportResult.OPTIMIZATION_SUCCEEDED -> "succeeded"
        ExportResult.OPTIMIZATION_ABANDONED_KEYFRAME_PLACEMENT_OPTIMAL_FOR_TRIM -> "abandoned_keyframe_placement_optimal_for_trim"
        ExportResult.OPTIMIZATION_ABANDONED_TRIM_AND_TRANSCODING_TRANSFORMATION_REQUESTED -> "abandoned_trim_and_transcoding_transformation_requested"
        ExportResult.OPTIMIZATION_ABANDONED_OTHER -> "abandoned_other"
        ExportResult.OPTIMIZATION_FAILED_EXTRACTION_FAILED -> "failed_extraction_failed"
        ExportResult.OPTIMIZATION_FAILED_FORMAT_MISMATCH -> "failed_format_mismatch"
        else -> "unknown_$value"
    }

    /** A copy is a video track that was transmuxed and did not name an encoder. */
    fun actualVideoMethod(videoProcess: Int?, videoEncoderName: String?): String {
        val encoderUsed = encoderNamed(videoEncoderName)
        return when (videoProcess) {
            ExportResult.CONVERSION_PROCESS_TRANSMUXED -> if (encoderUsed) "transcoded" else "copy"
            ExportResult.CONVERSION_PROCESS_TRANSCODED -> "transcoded"
            ExportResult.CONVERSION_PROCESS_TRANSMUXED_AND_TRANSCODED -> "mixed"
            ExportResult.CONVERSION_PROCESS_NA -> if (encoderUsed) "transcoded" else "na"
            null -> if (encoderUsed) "transcoded" else "unknown"
            else -> if (encoderUsed) "transcoded" else "unknown_$videoProcess"
        }
    }

    fun annotate(details: JSONObject, requestedMode: String, scope: String) {
        val videoProcess = details.optIntOrNull("videoConversionProcess")
        val audioProcess = details.optIntOrNull("audioConversionProcess")
        val optimization = details.optIntOrNull("optimizationResult")
        val videoEncoder = details.optString("videoEncoderName", "")
        details.put("requestedMode", requestedMode)
        details.put("scope", scope)
        details.put("videoConversionProcessName", conversionName(videoProcess))
        details.put("audioConversionProcessName", conversionName(audioProcess))
        details.put("actualVideoMethod", actualVideoMethod(videoProcess, videoEncoder))
        details.put("actualAudioMethod", conversionName(audioProcess))
        details.put("copyRequestMethodMismatch", requestedMode == "stream_copy" &&
            details.optString("actualVideoMethod") in setOf("mixed", "transcoded"))
        if (optimization != null) details.put("optimizationResultName", optimizationName(optimization))
        details.put(
            "encoderInvokedDespiteCopyRequest",
            requestedMode == "stream_copy" && encoderNamed(videoEncoder)
        )
    }

    private fun encoderNamed(name: String?): Boolean = !name.isNullOrBlank() && name != "null"

    data class ClipCounts(val copied: Int = 0, val mixed: Int = 0)

    fun directCounts(result: JSONObject, clipCount: Int): ClipCounts =
        when (result.optString("actualVideoMethod")) {
            "copy" -> ClipCounts(copied = clipCount)
            "mixed" -> ClipCounts(mixed = if (clipCount == 1) 1 else 0)
            else -> ClipCounts()
        }

    fun concatCounts(concat: JSONObject, intermediates: List<JSONObject>): ClipCounts {
        if (concat.optString("actualVideoMethod") != "copy") return ClipCounts()
        return ClipCounts(
            copied = intermediates.count { it.optString("actualVideoMethod") == "copy" },
            mixed = intermediates.count { it.optString("actualVideoMethod") == "mixed" }
        )
    }

    fun concatOutcome(concat: JSONObject, intermediates: List<JSONObject>): String {
        val finalStage = concat.optString("actualVideoMethod", "unknown")
        if (finalStage != "copy") return finalStage
        val methods = intermediates.map { it.optString("actualVideoMethod", "unknown") }.toSet()
        if (methods.isEmpty() || !methods.all { it in setOf("copy", "mixed", "transcoded") }) return "unknown"
        return when (methods) {
            setOf("copy") -> "copy"
            setOf("transcoded") -> "transcoded"
            else -> "mixed"
        }
    }

    fun verifiedFinal(attempts: JSONArray): JSONObject? =
        (attempts.length() - 1 downTo 0).firstNotNullOfOrNull { i ->
            attempts.optJSONObject(i)?.takeIf { it.optString("event") == "verified_final_export" }
        }

    private fun JSONObject.optIntOrNull(name: String): Int? {
        if (!has(name) || isNull(name)) return null
        return when (val value = get(name)) {
            is Int -> value
            is Long -> value.toInt()
            is Number -> value.toInt()
            else -> value.toString().toIntOrNull()
        }
    }
}
