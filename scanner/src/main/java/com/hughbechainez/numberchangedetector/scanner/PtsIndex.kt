package com.hughbechainez.numberchangedetector.scanner

data class SampleStamp(val ptsMs: Long, val sync: Boolean)

data class PtsIndex(val stamps: List<SampleStamp>, val complete: Boolean)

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
