package com.example.compilationmaker

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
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
    val inputDurationMs: Long? = null,
    val roiKey: String? = null,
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
    val timingEpoch: Int = LocalPerformanceHistory.TIMING_EPOCH,
    val outputDurationMs: Long? = null,
    val batch: Boolean = false,
    val refinementLaneLimit: Int? = null,
    val concurrentJobsAtStart: Int? = null, // includes this job; conservatively flags overlap while running
) {
    val inputDurationMs: Long? get() = workload.inputDurationMs
}

internal object PerformanceHistoryBuckets {
    private fun bucket(value: Long?, vararg ends: Long): Int? =
        value?.takeIf { it > 0 }?.let { n -> ends.indexOfFirst { n < it }.let { if (it < 0) ends.size else it } }

    fun roiKey(window: ScanWindow): String? {
        val values = listOf(window.xPercent, window.yPercent, window.widthPercent, window.heightPercent)
        if (values.any { !it.isFinite() || it !in 0f..1f } || window.widthPercent <= 0 || window.heightPercent <= 0) return null
        return values.joinToString(":") { (if (it == 0f) 0f else it).toBits().toString(16) }
    }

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

internal data class LocalPerformanceHistorySnapshot(
    val entries: List<PerformanceHistoryEntry> = emptyList(),
    val attemptedProfileIds: Set<String> = emptySet(),
)

/** Separate, bounded local file excluded from Android cloud/device backup. */
internal class LocalPerformanceHistory(context: Context) {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "local-performance-history.json"))

    fun snapshot(): List<PerformanceHistoryEntry> = readSnapshot().entries

    fun attemptedProfileIds(): Set<String> = readSnapshot().attemptedProfileIds

    fun readSnapshot(): LocalPerformanceHistorySnapshot = synchronized(lock) {
        runCatching { read() }.getOrNull() ?: LocalPerformanceHistorySnapshot()
    }

    fun markScanAttempted(profileId: String) = synchronized(lock) {
        if (profileId !in profiles) return@synchronized
        val previous = read() ?: return@synchronized
        if (profileId !in previous.attemptedProfileIds) {
            write(previous.copy(attemptedProfileIds = previous.attemptedProfileIds + profileId))
        }
    }

    fun record(entry: PerformanceHistoryEntry) = synchronized(lock) {
        if (!valid(entry)) return@synchronized
        val previous = read() ?: return@synchronized // future schema: do not overwrite
        if (previous.entries.any { it.executionId == entry.executionId }) return@synchronized
        write(LocalPerformanceHistorySnapshot(
            PerformanceHistoryBuckets.bounded(listOf(entry) + previous.entries),
            previous.attemptedProfileIds + entry.profileId
        ))
    }

    private fun write(snapshot: LocalPerformanceHistorySnapshot) {
        val rows = JSONArray()
        snapshot.entries.forEach { rows.put(encode(it)) }
        val attempted = JSONArray(snapshot.attemptedProfileIds.sorted())
        val bytes = JSONObject().put("schema", SCHEMA).put("entries", rows).put("attempted", attempted)
            .toString().toByteArray(Charsets.UTF_8)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun read(): LocalPerformanceHistorySnapshot? {
        val input = try {
            file.openRead()
        } catch (_: FileNotFoundException) {
            return LocalPerformanceHistorySnapshot()
        }
        val raw = input.bufferedReader(Charsets.UTF_8).use { reader ->
            val text = StringBuilder()
            val chunk = CharArray(4_096)
            while (true) {
                val received = reader.read(chunk)
                if (received < 0) break
                if (text.length + received > 512_000) return null
                text.append(chunk, 0, received)
            }
            text.toString()
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return LocalPerformanceHistorySnapshot()
        val schema = obj.optInt("schema", 0)
        if (schema != SCHEMA) return null
        val rows = obj.optJSONArray("entries") ?: JSONArray()
        val entries = (0 until minOf(rows.length(), 480)).mapNotNull {
            rows.optJSONObject(it)?.let { row -> runCatching { decode(row) }.getOrNull()?.takeIf(::valid) }
        }.let { PerformanceHistoryBuckets.bounded(it) }
        val attempted = obj.optJSONArray("attempted") ?: JSONArray()
        val markers = (0 until minOf(attempted.length(), 32)).mapNotNull {
            attempted.optString(it).takeIf { profile -> profile in profiles }
        }.toSet()
        return LocalPerformanceHistorySnapshot(entries, markers + entries.map { it.profileId })
    }

    private fun valid(e: PerformanceHistoryEntry): Boolean =
        runCatching { UUID.fromString(e.executionId).toString() == e.executionId }.getOrDefault(false) &&
            e.profileId in profiles && e.versionCode > 0 && e.timingEpoch > 0 && e.completedAtMs > 0 && e.scanMs in 1..MAX_STAGE &&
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
            .put("inputMs", inputDurationMs).put("outputMs", e.outputDurationMs)
            .put("roi", roiKey?.takeIf { it.matches(roiPattern) })
            .put("epoch", e.timingEpoch).put("batch", e.batch)
            .put("lanes", e.refinementLaneLimit).put("concurrent", e.concurrentJobsAtStart)
    }

    private fun decode(o: JSONObject): PerformanceHistoryEntry = with(o) {
        fun known(key: String, choices: Set<String>): String? = optString(key).takeIf { it in choices }
        fun bin(key: String, max: Int): Int? = optInt(key, -1).takeIf { it in 0..max }
        fun duration(key: String): Long? = optLong(key, -1).takeIf { it in 1..MAX_STAGE }
        val scan = getLong("s")
        val export = getLong("e")
        PerformanceHistoryEntry(
            getString("job"), getString("profile"),
            PerformanceWorkload(bin("duration", 4), bin("resolution", 4), bin("fps", 3), known("video", videoCodecs),
                known("audio", audioCodecs), known("quality", qualities), known("format", formats), known("style", styles),
                getBoolean("indexed"), getBoolean("fast"), getBoolean("hybrid"), bin("clipDuration", 4), bin("clipCount", 3),
                duration("inputMs"), optString("roi").takeIf { it.matches(roiPattern) }),
            scan, export, scan + export, known("actual", methods), getInt("ver"), getLong("at"),
            optInt("epoch", 0), duration("outputMs"), getBoolean("batch"),
            optInt("lanes", -1).takeIf { it in 1..32 }, optInt("concurrent", -1).takeIf { it in 1..64 }
        )
    }

    companion object {
        private val lock = Any()
        // Bump only when measurement boundaries or runtime algorithms become incompatible.
        const val TIMING_EPOCH = 1
        private const val SCHEMA = 1
        private val roiPattern = Regex("[0-9a-f]{1,8}(:[0-9a-f]{1,8}){3}")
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