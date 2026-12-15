package com.example.compilationmaker

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class PerformanceWorkload(
    val inputDurationBucket: Int?, // 0 = under 5 min; 1 = 5–20; 2 = 20–45; 3 = 45–75; 4 = over 75
    val resolutionBucket: Int?, // display orientation invariant; shorter side
    val frameRateBucket: Int?,
    val videoCodec: String?,
    val audioCodec: String?,
    val quality: String?,
    val format: String?,
    val transitionStyle: String?,
    val indexed: Boolean,
    val fast: Boolean,
    val hybrid: Boolean,
    val clipDurationBucket: Int?,
    val clipCountBucket: Int?,
) {
    val hasComparableMedia: Boolean
        get() = inputDurationBucket != null && resolutionBucket != null && frameRateBucket != null &&
            videoCodec != null && audioCodec != null
}

internal data class PerformanceHistoryEntry(
    val executionId: String,
    val profileId: String,
    val workload: PerformanceWorkload,
    val scanMs: Long,
    val exportMs: Long,
    val totalMs: Long,
    val actualVideoMethod: String?,
    val versionCode: Int,
    val completedAtMs: Long,
)

internal object PerformanceHistoryBuckets {
    private fun bucket(value: Long?, vararg ends: Long): Int? =
        value?.takeIf { it > 0 }?.let { n -> ends.indexOfFirst { n < it }.let { if (it < 0) ends.size else it } }

    fun inputDuration(ms: Long?): Int? = bucket(ms, 300_000, 1_200_000, 2_700_000, 4_500_000)
    fun resolution(width: Long?, height: Long?): Int? =
        if (width == null || height == null) null else bucket(minOf(width, height), 600, 900, 1_200, 1_800)
    fun frameRate(rate: Double?): Int? = rate?.takeIf { it.isFinite() && it >= 1 && it <= 480 }?.let {
        when { it < 27 -> 0; it < 45 -> 1; it < 75 -> 2; else -> 3 }
    }
    fun clipDuration(ms: Long?): Int? = bucket(ms, 30_000, 120_000, 600_000, 1_800_000)
    fun clipCount(count: Long?): Int? = bucket(count, 2, 4, 8)

    fun bounded(entries: List<PerformanceHistoryEntry>, limit: Int = 240): List<PerformanceHistoryEntry> =
        entries.distinctBy { it.executionId }.sortedByDescending { it.completedAtMs }.take(limit)
}

/** Separate, versioned app-private preference. No path, URI, name, raw codec string or account data. */
internal class LocalPerformanceHistory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("local_performance_history", Context.MODE_PRIVATE)

    fun snapshot(): List<PerformanceHistoryEntry> = synchronized(lock) { read()?.second.orEmpty() }

    fun record(entry: PerformanceHistoryEntry) = synchronized(lock) {
        if (!valid(entry)) return@synchronized
        val previous = read() ?: return@synchronized // future schema: do not overwrite
        if (previous.second.any { it.executionId == entry.executionId }) return@synchronized
        val rows = JSONArray()
        PerformanceHistoryBuckets.bounded(listOf(entry) + previous.second).forEach { rows.put(encode(it)) }
        prefs.edit().putString(KEY, JSONObject().put("schema", SCHEMA).put("entries", rows).toString()).commit()
        Unit
    }

    private fun read(): Pair<Int, List<PerformanceHistoryEntry>>? {
        val raw = prefs.getString(KEY, null) ?: return SCHEMA to emptyList()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return SCHEMA to emptyList()
        val schema = obj.optInt("schema", 0)
        if (schema != SCHEMA) return null
        val rows = obj.optJSONArray("entries") ?: return SCHEMA to emptyList()
        return schema to (0 until minOf(rows.length(), 480)).mapNotNull {
            rows.optJSONObject(it)?.let { row -> runCatching { decode(row) }.getOrNull()?.takeIf(::valid) }
        }.let { PerformanceHistoryBuckets.bounded(it) }
    }

    private fun valid(e: PerformanceHistoryEntry): Boolean =
        runCatching { UUID.fromString(e.executionId).toString() == e.executionId }.getOrDefault(false) &&
            e.profileId in profiles && e.versionCode > 0 && e.completedAtMs > 0 && e.scanMs in 1..MAX_STAGE &&
            e.exportMs in 1..MAX_STAGE && e.totalMs == e.scanMs + e.exportMs

    private fun encode(e: PerformanceHistoryEntry): JSONObject = with(e.workload) {
        JSONObject().put("job", e.executionId).put("profile", e.profileId).put("ver", e.versionCode)
            .put("at", e.completedAtMs).put("s", e.scanMs).put("e", e.exportMs)
            .put("actual", e.actualVideoMethod?.takeIf { it in methods })
            .put("duration", inputDurationBucket).put("resolution", resolutionBucket).put("fps", frameRateBucket)
            .put("video", videoCodec?.takeIf { it in videoCodecs }).put("audio", audioCodec?.takeIf { it in audioCodecs })
            .put("quality", quality?.takeIf { it in qualities }).put("format", format?.takeIf { it in formats })
            .put("style", transitionStyle?.takeIf { it in styles })
            .put("indexed", indexed).put("fast", fast).put("hybrid", hybrid)
            .put("clipDuration", clipDurationBucket).put("clipCount", clipCountBucket)
    }

    private fun decode(o: JSONObject): PerformanceHistoryEntry = with(o) {
        fun known(key: String, choices: Set<String>): String? = optString(key).takeIf { it in choices }
        fun bin(key: String, max: Int): Int? = optInt(key, -1).takeIf { it in 0..max }
        val scan = getLong("s")
        val export = getLong("e")
        PerformanceHistoryEntry(
            getString("job"), getString("profile"),
            PerformanceWorkload(bin("duration", 4), bin("resolution", 4), bin("fps", 3), known("video", videoCodecs),
                known("audio", audioCodecs), known("quality", qualities), known("format", formats), known("style", styles),
                getBoolean("indexed"), getBoolean("fast"), getBoolean("hybrid"), bin("clipDuration", 4), bin("clipCount", 3)),
            scan, export, scan + export, known("actual", methods), getInt("ver"), getLong("at")
        )
    }

    companion object {
        private val lock = Any()
        private const val KEY = "history"
        private const val SCHEMA = 1
        private const val MAX_STAGE = 86_400_000L
        private val profiles = setOf("FAST_REUSE", "FAST", "FAST_TURBO_45", "HYPER_15", "HYPER_10")
        private val methods = setOf("copy", "transcoded", "mixed")
        private val qualities = setOf("Low", "Medium", "High")
        private val formats = setOf("Mp4", "Webm", "Mov")
        private val styles = setOf("Instant", "Gradual")
        private val videoCodecs = setOf("video/avc", "video/hevc", "video/av01", "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "other")
        private val audioCodecs = setOf("audio/mp4a-latm", "audio/opus", "audio/vorbis", "audio/mpeg", "audio/raw", "none", "other")

        fun videoCodec(mime: String?): String? = mime?.takeIf { it.startsWith("video/") }?.let { if (it in videoCodecs) it else "other" }
        fun audioCodec(mime: String?): String? = when {
            mime == "none" -> "none"
            mime?.startsWith("audio/") == true -> if (mime in audioCodecs) mime else "other"
            else -> null
        }
    }
}