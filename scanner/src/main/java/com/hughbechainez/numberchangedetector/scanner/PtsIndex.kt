package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

data class SampleStamp(val ptsMs: Long, val sync: Boolean)

data class PtsIndex(val stamps: List<SampleStamp>, val complete: Boolean)

data class PtsIndexBuildResult(
    val index: PtsIndex?,
    val buildMs: Long,
    val samples: Int,
    val keyframes: Int,
    val complete: Boolean,
    val errorType: String? = null
)

private const val MAX_PTS_INDEX_SAMPLES = 200_000

fun scanBuildsPtsIndex(): Boolean = false

fun buildPtsIndex(context: Context, sourceUri: Uri): PtsIndexBuildResult {
    val started = android.os.SystemClock.elapsedRealtime()
    val extractor = MediaExtractor()
    fun failure(errorType: String): PtsIndexBuildResult = PtsIndexBuildResult(
        index = null,
        buildMs = android.os.SystemClock.elapsedRealtime() - started,
        samples = 0,
        keyframes = 0,
        complete = false,
        errorType = errorType
    )
    return try {
        extractor.setDataSource(context, sourceUri, null)
        val track = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: return failure("missing_video_track")
        extractor.selectTrack(track)
        val stamps = ArrayList<SampleStamp>()
        var complete = true
        while (true) {
            val sampleUs = extractor.sampleTime
            if (sampleUs < 0L) break
            appendPtsStamp(
                stamps,
                SampleStamp(
                    ptsMs = sampleUs / 1_000L,
                    sync = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                )
            )
            if (stamps.size >= MAX_PTS_INDEX_SAMPLES) {
                val hasMore = extractor.advance() && extractor.sampleTime >= 0L
                complete = !hasMore
                break
            }
            if (!extractor.advance()) break
        }
        val index = PtsIndex(stamps.toList(), complete)
        PtsIndexBuildResult(
            index = index,
            buildMs = android.os.SystemClock.elapsedRealtime() - started,
            samples = index.stamps.size,
            keyframes = index.stamps.count { it.sync },
            complete = index.complete
        )
    } catch (failure: Exception) {
        failure(failure.javaClass.simpleName)
    } finally {
        extractor.release()
    }
}

internal fun appendPtsStamp(stamps: MutableList<SampleStamp>, stamp: SampleStamp) {
    val previous = stamps.lastOrNull()
    if (previous?.ptsMs == stamp.ptsMs) {
        if (stamp.sync && !previous.sync) stamps[stamps.lastIndex] = previous.copy(sync = true)
    } else {
        stamps += stamp
    }
}

internal fun presentationTimesFromIndex(index: PtsIndex, startMs: Long, endMs: Long): List<Long> {
    if (!index.complete || index.stamps.isEmpty() || endMs < startMs) return emptyList()
    val first = index.stamps.binarySearch { it.ptsMs.compareTo(startMs) }
        .let { if (it >= 0) it else -it - 1 }
    val result = ArrayList<Long>()
    for (position in first until index.stamps.size) {
        val ptsMs = index.stamps[position].ptsMs
        if (ptsMs > endMs) break
        result += ptsMs
    }
    return result
}

internal fun previousSyncMs(index: PtsIndex?, timeMs: Long): Long? = index
    ?.stamps
    ?.asSequence()
    ?.filter { it.sync && it.ptsMs <= timeMs }
    ?.lastOrNull()
    ?.ptsMs

internal fun nextSyncMs(index: PtsIndex?, timeMs: Long): Long? = index
    ?.stamps
    ?.asSequence()
    ?.firstOrNull { it.sync && it.ptsMs >= timeMs }
    ?.ptsMs

fun clipEdgesAreSync(index: PtsIndex?, startMs: Long, endMs: Long): Boolean {
    if (index?.complete != true) return false
    return index.stamps.any { it.ptsMs == startMs && it.sync } &&
        index.stamps.any { it.ptsMs == endMs && it.sync }
}

internal fun meanAbsLumaDeviation(thumb: IntArray): Int {
    require(thumb.isNotEmpty())
    val mean = thumb.sum().toLong() / thumb.size
    return (thumb.sumOf { kotlin.math.abs(it - mean).toLong() } / thumb.size).toInt()
}

internal fun shouldSkipAggressiveBinarize(thumb: IntArray): Boolean = meanAbsLumaDeviation(thumb) < 3
