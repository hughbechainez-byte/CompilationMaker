package com.hughbechainez.numberchangedetector.scanner

internal fun coarseLumaThumb(
    pixels: IntArray,
    width: Int,
    height: Int,
    edge: Int = 16
): IntArray {
    require(width > 0 && height > 0 && edge > 0)
    // A recognizer can reuse scratch space from a larger frame. Never sample stale pixels.
    require(width.toLong() * height <= pixels.size)
    val result = IntArray(edge * edge)
    for (y in 0 until edge) {
        val sampleY = y * height / edge
        for (x in 0 until edge) {
            val sampleX = x * width / edge
            val pixel = pixels[sampleY * width + sampleX]
            result[y * edge + x] = (
                ((pixel shr 16) and 0xff) * 30 +
                    ((pixel shr 8) and 0xff) * 59 +
                    (pixel and 0xff) * 11
                ) / 100
        }
    }
    return result
}

internal fun meanAbsLumaDelta(left: IntArray, right: IntArray): Int {
    require(left.isNotEmpty() && left.size == right.size)
    var sum = 0L
    for (index in left.indices) sum += kotlin.math.abs(left[index] - right[index])
    return (sum / left.size).toInt()
}

internal fun preOcrShouldSkip(
    previous: IntArray?,
    current: IntArray,
    exactPresentationTime: Boolean
): Boolean = !exactPresentationTime && previous != null && meanAbsLumaDelta(previous, current) < 4

/** A small high-contrast stroke can disappear in a 256-sample mean. Reject that case
 * in FAST_REUSE and never carry a blank past a visibly changed thumbnail. */
internal fun stableCoarseThumb(previous: IntArray?, current: IntArray, blank: Boolean): Boolean {
    if (previous == null || previous.size != current.size) return false
    if (blank) return previous.contentEquals(current)
    return previous.indices.all { kotlin.math.abs(previous[it] - current[it]) < 64 }
}
