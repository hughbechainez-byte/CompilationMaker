package com.hughbechainez.numberchangedetector.scanner

import android.graphics.Bitmap

/** Lane-local, bounded cache. Even a one-pixel difference requires fresh recognition. */
internal class RoiRecognitionCache {
    private data class Entry(val pixels: IntArray, val evidence: DigitEvidence)
    private val entries = ArrayList<Entry>(4)
    private var buffer = IntArray(0)
    private var width = 0
    private var height = 0
    private var aggressive = false
    private var eligible = false

    fun match(crop: Bitmap, aggressive: Boolean): DigitEvidence? {
        val count = crop.width.toLong() * crop.height
        eligible = count in 1..65536
        if (!eligible) return null
        if (width != crop.width || height != crop.height || this.aggressive != aggressive) {
            entries.clear()
            width = crop.width
            height = crop.height
            this.aggressive = aggressive
            buffer = IntArray(count.toInt())
        }
        crop.getPixels(buffer, 0, width, 0, 0, width, height)
        return entries.firstOrNull { it.pixels.contentEquals(buffer) }?.evidence
    }

    fun remember(evidence: DigitEvidence) {
        if (!eligible || (evidence.status != DigitRecognitionStatus.PARSED &&
                evidence.status != DigitRecognitionStatus.NO_TEXT && evidence.status != DigitRecognitionStatus.NO_VALID_INTEGER)) return
        val spare = if (entries.size == 4) entries.removeAt(0).pixels else IntArray(buffer.size)
        entries.add(Entry(buffer, evidence))
        buffer = spare
    }
}
