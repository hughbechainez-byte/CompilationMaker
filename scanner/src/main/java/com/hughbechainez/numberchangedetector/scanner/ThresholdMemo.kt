package com.hughbechainez.numberchangedetector.scanner

/** One lane and preprocessing branch only. Raw inference always runs. Reuse a threshold
 * retry only after the complete binary input produced the same result at two different
 * times. No sampling or similarity threshold is used. Remeasure after four hits.
 */
internal class ThresholdMemo {
    data class Request(val memo: ThresholdMemo, val timeMs: Long, val provider: String, val exact: Boolean)
    private class Entry(
        val bits: LongArray,
        val result: DigitRecognition,
        val time: Long,
        var confirmed: Boolean = false,
        var hits: Int = 0,
        var conflict: Boolean = false
    )

    private var width = 0
    private var height = 0
    private var provider = ""
    private var exact = false
    private val entries = ArrayList<Entry>(4)
    private var packed = LongArray(0)
    private var eligible = false

    fun reset() {
        eligible = false
        entries.clear()
    }

    fun match(
        width: Int, height: Int, pixels: IntArray,
        provider: String, exact: Boolean
    ): DigitRecognition? {
        val length = width.toLong() * height
        eligible = width > 0 && height > 0 && length in 1L..131_072L && length <= pixels.size
        if (this.width != width || this.height != height || this.provider != provider || this.exact != exact) {
            this.width = width
            this.height = height
            this.provider = provider
            this.exact = exact
            entries.clear()
        }
        if (!eligible) return null
        val words = (length.toInt() + 63) / 64
        if (packed.size == words) packed.fill(0L) else packed = LongArray(words)
        for (i in 0 until length.toInt()) {
            when (pixels[i]) {
                -1 -> packed[i / 64] = packed[i / 64] or (1L shl (i % 64))
                -16777216 -> Unit
                else -> {
                    eligible = false
                    return null
                }
            }
        }
        val hit = entries.firstOrNull { it.bits.contentEquals(packed) } ?: return null
        if (hit.conflict || !hit.confirmed || hit.hits >= 4) return null
        hit.hits++
        return hit.result.copy(elapsedMs = 0L, branch = "verified-threshold")
    }

    fun observe(time: Long, result: DigitRecognition) {
        if (!eligible) return
        val existing = entries.firstOrNull { it.bits.contentEquals(packed) }
        val value = result.value
        val reliable = result.branch == "adaptive-threshold" && (
            (result.status == DigitRecognitionStatus.NO_TEXT && value == null) ||
                (result.status == DigitRecognitionStatus.PARSED && value != null && value in 0..999 &&
                    value != 6 && value != 9 && result.confidence in .90f..1f)
            )
        if (existing != null) {
            if (!reliable || existing.result.value != value || existing.result.status != result.status) {
                existing.conflict = true
            } else if (existing.time != time) {
                existing.confirmed = true
                existing.hits = 0
            }
        } else if (reliable) {
            val slot = if (entries.size == 4) entries.removeAt(0).bits else LongArray(packed.size)
            entries += Entry(packed.copyInto(slot), result, time)
        }
    }
}
