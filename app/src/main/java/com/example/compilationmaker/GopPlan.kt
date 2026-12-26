package com.example.compilationmaker

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * One row per merged cut. The possible interior is an estimate in source time,
 * never evidence that a muxer copied anything. Do not round a sync point into a cut.
 */
internal data class GopWindow(
    val cut: SegmentWindow, val nextSyncUs: Long, val lastSyncUs: Long
) {
    val startUs = Math.multiplyExact(cut.startMs, 1000L)
    val endUs = Math.multiplyExact(cut.endMs, 1000L)
    val interiorUs = if (nextSyncUs in startUs until endUs &&
        lastSyncUs in (nextSyncUs + 1)..endUs) lastSyncUs - nextSyncUs else 0L
    val prefixUs get() = nextSyncUs - startUs
    val suffixUs get() = endUs - lastSyncUs
    val aligned get() = interiorUs > 0 && prefixUs == 0L && suffixUs == 0L

    // A sub-millisecond GOP edge must not be rounded for the millisecond clip API.
    fun pieces(): List<GopPiece>? {
        if (interiorUs == 0L || nextSyncUs % 1000 != 0L || lastSyncUs % 1000 != 0L) return null
        val from = nextSyncUs / 1000
        val to = lastSyncUs / 1000
        return buildList {
            if (from > cut.startMs) add(GopPiece(SegmentWindow(cut.startMs, from), false))
            add(GopPiece(SegmentWindow(from, to), true))
            if (to < cut.endMs) add(GopPiece(SegmentWindow(to, cut.endMs), false))
        }
    }
}

internal data class GopPiece(val range: SegmentWindow, val copy: Boolean)

internal class GopPlan(val windows: List<GopWindow>, val baselineAvc: Boolean) {
    val interiorUs = windows.sumOf { it.interiorUs }
    val durationUs = windows.sumOf { it.endUs - it.startUs }
    val edgeCount = windows.filter { it.interiorUs > 0L }.sumOf { (if (it.prefixUs > 0) 1 else 0) + (if (it.suffixUs > 0) 1 else 0) }
    val hasOnlyPrefixes = windows.isNotEmpty() && windows.all { it.interiorUs > 0 && it.prefixUs > 0 }
    val aligned = windows.isNotEmpty() && windows.all { it.aligned }

    fun candidate(): String {
        if (aligned) return "aligned"
        if (windows.isEmpty() || windows.any { it.interiorUs == 0L }) return "no_full_gop"
        if (windows.any { it.pieces() == null }) return "sub_ms_sync"
        if (edgeCount > 48 || windows.any { window ->
                listOf(window.prefixUs, window.suffixUs).any { it in 1L..99_999L }
            }) return "edge_setup_cost"
        if (interiorUs < 5_000_000L || interiorUs.toDouble() / durationUs < .75) return "small_interior"
        if (!baselineAvc) return "reorder_or_profile_unknown"
        return "eligible"
    }

    fun log(result: JSONObject) {
        val valid = windows.filter { it.interiorUs > 0 }
        result.put("gopWindows", windows.size).put("gopWindowsWithInterior", valid.size)
            .put("gopAlignedWindows", windows.count { it.aligned })
            .put("gopInteriorUs", interiorUs).put("gopEdgeEncodeCount", edgeCount)
            .put("gopEligiblePrefixUs", valid.sumOf { it.prefixUs })
            .put("gopEligibleSuffixUs", valid.sumOf { it.suffixUs })
            .put("gopPlanReason", candidate())
            .put("gopPotentialCopyPercent", if (durationUs > 0L) (100.0 * interiorUs / durationUs).toInt() else 0)
            .put("gopSpliceEnabled", false)
    }
}

internal suspend fun planGops(context: Context, source: Uri, cuts: List<SegmentWindow>): GopPlan? {
    if (cuts.size !in 1..128 || source.scheme !in setOf("content", "file")) return null
    val coroutine = currentCoroutineContext()
    return try {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, source, null)
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            val index = formats.indices.singleOrNull { formats[it].getString("mime") == "video/avc" }
                ?: return null
            val video = formats[index]
            val audio = formats.filterIndexed { i, _ -> i != index }
            if (audio.size > 1 || audio.any { it.getString("mime") != "audio/mp4a-latm" }) return null
            if (video.containsKey("rotation-degrees") && video.getInteger("rotation-degrees") != 0) return null
            val baseline = video.containsKey("profile") && video.getInteger("profile") in setOf(
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline
            )
            extractor.selectTrack(index)
            val began = SystemClock.elapsedRealtime()
            fun sync(pts: Long, mode: Int): Long {
                coroutine.ensureActive()
                extractor.seekTo(pts, mode)
                return if (extractor.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC) extractor.sampleTime else -1L
            }
            val rows = mutableListOf<GopWindow>()
            for (cut in cuts) {
                // Avoid penalizing slow document providers or trying to index an entire file.
                if (SystemClock.elapsedRealtime() - began > 750L) return null
                if (cut.startMs < 0 || cut.endMs <= cut.startMs || cut.endMs > Long.MAX_VALUE / 1000L) return null
                rows += GopWindow(cut, sync(cut.startMs * 1000L, MediaExtractor.SEEK_TO_NEXT_SYNC),
                    sync(cut.endMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC))
            }
            GopPlan(rows, baseline)
        } finally {
            extractor.release()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        coroutine.ensureActive()
        null
    }
}

internal fun codecAcceleration(name: String?): String {
    if (name.isNullOrBlank() || Build.VERSION.SDK_INT < 29) return "unknown"
    return runCatching {
        val codec = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull {
            it.name == name || it.canonicalName == name
        }
        when {
            codec?.isHardwareAccelerated == true -> "hardware"
            codec?.isSoftwareOnly == true -> "software"
            else -> "unknown"
        }
    }.getOrDefault("unknown")
}

internal fun mismatchFields(a: MediaFormat, b: MediaFormat): List<String> {
    val keys = listOf("width", "height", "profile", "level", "crop-left", "crop-right", "crop-top",
        "crop-bottom", "sar-width", "sar-height", "rotation-degrees", "color-standard",
        "color-transfer", "color-range", "bit-depth", "bit-depth-luma", "bit-depth-chroma")
    return buildList {
        if (a.getString("mime") != b.getString("mime")) add("mime")
        for (field in keys) {
            fun value(f: MediaFormat) = if (f.containsKey(field)) f.getInteger(field) else null
            if (value(a) != value(b)) add(field)
        }
        for (key in listOf("csd-0", "csd-1")) {
            val original = a.getByteBuffer(key)
            val encoded = b.getByteBuffer(key)
            when {
                original == null || !original.hasRemaining() || encoded == null || !encoded.hasRemaining() ->
                    add("$key-unavailable")
                original != encoded -> add(key)
            }
        }
    }
}

/** Only a positive first cut forces Media3 to transcode on the direct path. */
internal fun GopPlan.allowShortDirect(sdk: Int): Boolean =
    sdk >= 31 && durationUs >= 5_000_000L && !aligned && windows.firstOrNull()?.startUs?.let { it > 0L } == true

/** One representative, bounded prefix. No attempt to feed a fractional sync point to a ms API. */
internal fun GopPlan.trimProbe(): SegmentWindow? {
    if (!hasOnlyPrefixes || windows.size < 3 || durationUs < 120_000_000L) return null
    val row = windows.firstOrNull {
        it.prefixUs in 150_000L..2_000_000L && it.nextSyncUs % 1000 == 0L
    } ?: return null
    return SegmentWindow(row.cut.startMs, row.nextSyncUs / 1000L)
}

internal fun edgeMismatches(context: Context, uri: Uri, file: java.io.File): List<String> {
    val input = MediaExtractor()
    try {
        input.setDataSource(context, uri, null)
        val edge = MediaExtractor()
        try {
            edge.setDataSource(file.absolutePath)
            return mismatchFields(input.getTrackFormat(input.videoIndex()), edge.getTrackFormat(edge.videoIndex()))
        } finally {
            edge.release()
        }
    } finally {
        input.release()
    }
}

private fun MediaExtractor.videoIndex() = (0 until trackCount).single {
    getTrackFormat(it).getString("mime") == "video/avc"
}
