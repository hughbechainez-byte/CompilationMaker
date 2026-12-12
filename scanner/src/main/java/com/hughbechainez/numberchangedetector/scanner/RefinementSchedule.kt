package com.hughbechainez.numberchangedetector.scanner

internal fun refinementBinaryShouldContinue(low: Int, high: Int, sampleTimes: List<Long>): Boolean {
    if (low >= high) return false
    require(low >= 0 && high < sampleTimes.size)
    val count = high - low + 1
    val spanMs = sampleTimes[high] - sampleTimes[low]
    return low < high && count > 15 && !(spanMs <= 2_500L && count <= 20)
}

internal fun forwardFillRange(low: Int, high: Int, lastIndex: Int): IntRange {
    require(low >= 0 && high >= low && lastIndex >= 0)
    val start = (low - 6).coerceAtLeast(0)
    val end = (high + 8).coerceAtMost(lastIndex)
    return start..end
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
