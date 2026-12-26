package com.hughbechainez.numberchangedetector.scanner

internal fun refinementBinaryShouldContinue(low: Int, high: Int, sampleTimes: List<Long>): Boolean {
    if (low >= high) return false
    require(low >= 0 && high < sampleTimes.size)
    val count = high - low + 1
    val spanMs = sampleTimes[high] - sampleTimes[low]
    return low < high && count > 15 && !(spanMs <= 2_500L && count <= 20)
}

internal fun laneCountForCheckpoints(timesSize: Int, requested: Int): Int {
    require(timesSize >= 0)
    if (timesSize <= 8) return 1
    return requested.coerceIn(1, minOf(3, timesSize))
}

internal fun laneCountForBrackets(bracketCount: Int, requested: Int): Int {
    require(bracketCount >= 0)
    if (bracketCount == 0) return 1
    return requested.coerceIn(1, minOf(3, bracketCount))
}

internal fun persistentConfirmationRanges(low: Int, lastIndex: Int): List<IntRange> {
    require(low >= 0 && lastIndex >= 0 && low <= lastIndex)
    val narrowEnd = minOf(lastIndex, low + 2)
    val narrow = low..narrowEnd
    val fallback = maxOf(0, low - 6)..minOf(lastIndex, low + 8)
    return if (narrow == fallback) listOf(narrow) else listOf(narrow, fallback)
}

internal fun forwardFillRange(low: Int, high: Int, lastIndex: Int): IntRange {
    require(low >= 0 && high >= low && lastIndex >= 0)
    val start = (low - 6).coerceAtLeast(0)
    val end = (high + 8).coerceAtMost(lastIndex)
    return start..end
}

// FAST_REUSE uses grouped confirmation probes, but each lane still owns one
// ordered decoder. Keep the FAST-only OCR and coarse lookahead gates separate.
internal fun canDeferDenseFill(profile: ScanProfile, indexed: Boolean, lanes: Int): Boolean =
    indexed && lanes == 1 && (profile == ScanProfile.FAST || profile == ScanProfile.FAST_REUSE)

internal fun isDenseFillWindow(sampleTimes: List<Long>, range: IntRange): Boolean =
    range.first >= 0 && range.last < sampleTimes.size && range.first < range.last &&
        (range.first until range.last).all { sampleTimes[it + 1] - sampleTimes[it] in 1L..50L }

/** Preserve decode order while deferring the unused suffix of a dense confirmation window. */
internal class ForwardFillCursor(private val indices: List<Int>) {
    private var next = 0
    val remaining: Int get() = indices.size - next
    val lastPending: Int? get() = indices.lastOrNull()?.takeIf { remaining > 0 }

    suspend fun through(index: Int, read: suspend (Int) -> Unit) {
        while (next < indices.size && indices[next] <= index) {
            read(indices[next])
            next++
        }
    }
}

internal fun prefetchForwardFill(sampleTimes: List<Long>, range: IntRange): Boolean {
    if (range.isEmpty() || range.count() < 2) return false
    if (range.first < 0 || range.last >= sampleTimes.size) return false
    val positiveSteps = range.zipWithNext()
        .map { (left, right) -> sampleTimes[right] - sampleTimes[left] }
        .filter { it > 0L }
    if (positiveSteps.isEmpty()) return false
    val sortedSteps = positiveSteps.sorted()
    val middle = sortedSteps.size / 2
    val median = if (sortedSteps.size % 2 == 0) {
        (sortedSteps[middle - 1] + sortedSteps[middle]) / 2L
    } else {
        sortedSteps[middle]
    }
    return median <= 200L
}

/** Use the original checkpoint reads, before despiking can fill unreadable gaps. */
internal fun hasTooFewReadableCheckpoints(coarse: List<StatePoint>): Boolean =
    coarse.count { it.value != null } * 2L < coarse.size

/** Only skip preliminary Turbo work when the full fallback is already mandatory. */
internal fun shouldSkipTurboPreFallbackRefinement(
    profile: ScanProfile,
    nonSequential: Boolean,
    tooFewReadable: Boolean,
    hasBrackets: Boolean
): Boolean = hasBrackets && (nonSequential || tooFewReadable) && when (profile) {
    ScanProfile.FAST_TURBO_45, ScanProfile.HYPER_15, ScanProfile.HYPER_10 -> true
    else -> false
}
