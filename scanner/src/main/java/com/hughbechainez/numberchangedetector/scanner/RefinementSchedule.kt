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
