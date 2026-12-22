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

    /** Pack a separate shape before remember() rotates the lane's pixel buffer. */
    fun currentShape(overlays: CoarseOverlayCache): CoarseOverlayCache.Shape? =
        if (eligible) overlays.shape(width, height, buffer) else null

    fun remember(evidence: DigitEvidence) {
        if (!eligible || (evidence.status != DigitRecognitionStatus.PARSED &&
                evidence.status != DigitRecognitionStatus.NO_TEXT && evidence.status != DigitRecognitionStatus.NO_VALID_INTEGER)) return
        val spare = if (entries.size == 4) entries.removeAt(0).pixels else IntArray(buffer.size)
        entries.add(Entry(buffer, evidence))
        buffer = spare
    }
}

/** Reuse coarse classifications only for two-tone overlays independently read the same way twice. */
internal class CoarseOverlayCache {
    internal class Shape(val width: Int, val height: Int, val pixels: ByteArray) {
        private val hash = 31 * (31 * width + height) + pixels.contentHashCode()
        override fun hashCode() = hash
        override fun equals(other: Any?) = other is Shape && width == other.width && height == other.height &&
            pixels.contentEquals(other.pixels)
    }
    private data class Entry(val evidence: DigitEvidence, var confirmed: Boolean = false, var hits: Int = 0, var conflict: Boolean = false)
    private val entries = object : LinkedHashMap<Shape, Entry>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Shape, CoarseOverlayCache.Entry>?) = size > 24
    }

    fun shape(width: Int, height: Int, colors: IntArray): Shape? {
        if (colors.size !in 32..32768 || width.toLong() * height != colors.size.toLong()) return null
        val packed = ByteArray((colors.size + 3) / 4)
        var dark = 0
        var light = 0
        for (i in colors.indices) {
            val c = colors[i]
            val y = ((c shr 16 and 255) + 2 * (c shr 8 and 255) + (c and 255)) / 4
            val level = when {
                y < 96 -> { dark++; 0 }
                y > 192 -> { light++; 2 }
                else -> 1
            }
            packed[i / 4] = (packed[i / 4].toInt() or (level shl (i % 4 * 2))).toByte()
        }
        if (minOf(dark, light) < 12 || maxOf(dark, light) * 100 < colors.size * 70 ||
            (dark + light) * 100 < colors.size * 90) return null
        return Shape(width, height, packed)
    }

    @Synchronized fun match(shape: Shape?): DigitEvidence? {
        val entry = entries[shape] ?: return null
        if (entry.conflict || !entry.confirmed || entry.hits >= 6) return null
        entry.hits++
        return entry.evidence
    }

    @Synchronized fun observe(shape: Shape?, evidence: DigitEvidence) {
        if (shape == null) return
        val entry = entries[shape]
        if (entry == null) {
            if (evidence.parsedNumber != null && evidence.confidence >= .65f) entries[shape] = Entry(evidence)
        } else if (evidence.parsedNumber != entry.evidence.parsedNumber || evidence.confidence < .65f) {
            entry.conflict = true
        } else if (evidence.requestedTimeMs != entry.evidence.requestedTimeMs) {
            entry.confirmed = true
            entry.hits = 0
        }
    }
}
