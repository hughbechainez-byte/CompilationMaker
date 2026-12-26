package com.hughbechainez.numberchangedetector.scanner

/** A lane's shadow classifier sees only actual OCR reads. It cannot supply a digit to the scanner.
 * A source, ROI, rotation and decoder lane each have a separate lifetime. The template is an
 * adaptive 16 by 16 binary image. No images or digit values are written to scan diagnostics.
 */
internal class NumericTemplateShadow {
    private data class Template(
        val bits: LongArray, val value: Int, val timeMs: Long, var confirmed: Boolean = false
    )

    private val templates = ArrayList<Template>(MAX_TEMPLATES)
    private var width = 0
    private var height = 0
    private var provider = ""
    private var exact = false

    fun reset() = templates.clear()

    fun observe(
        width: Int, height: Int, pixels: IntArray,
        provider: String, exact: Boolean, evidence: DigitEvidence,
        count: (String, Long) -> Unit
    ) {
        if (this.width != width || this.height != height || this.provider != provider || this.exact != exact) {
            templates.clear()
            this.width = width
            this.height = height
            this.provider = provider
            this.exact = exact
        }
        // A blank is useful negative evidence, never a trusted digit label.
        val blank = evidence.status == DigitRecognitionStatus.NO_TEXT && evidence.parsedNumber == null
        if (blank) count("numericShadowBlankChecks", 1L)
        if (width < 16 || height < 16 || width.toLong() * height != pixels.size.toLong()) return
        val thumb = coarseLumaThumb(pixels, width, height)
        val lo = thumb.minOrNull() ?: return
        val hi = thumb.maxOrNull() ?: return
        if (hi - lo < 64) return
        val threshold = (lo + hi) / 2
        val bits = LongArray(4)
        var on = 0
        for (i in thumb.indices) {
            if (thumb[i] > threshold) {
                bits[i / 64] = bits[i / 64] or (1L shl (i % 64))
                on++
            }
        }
        if (on !in 6..250) return

        var best: Template? = null
        var distance = Int.MAX_VALUE
        var ambiguous = false
        for (template in templates) {
            var d = 0
            for (word in bits.indices) d += (bits[word] xor template.bits[word]).countOneBits()
            if (d > MAX_DISTANCE) continue
            if (best != null && best.value != template.value) ambiguous = true
            if (d < distance || (d == distance && template.confirmed)) {
                best = template
                distance = d
            }
        }
        val value = evidence.parsedNumber
        val reliable = value != null && value in 0..999 && value != 6 && value != 9 &&
            evidence.status == DigitRecognitionStatus.PARSED && evidence.confidence in .90f..1f &&
            (!exact || evidence.actualFramePtsMs == evidence.requestedTimeMs)
        when {
            ambiguous -> count("numericShadowAmbiguous", 1)
            best != null && best.confirmed -> {
                count("numericShadowPredictions", 1)
                count(when {
                    blank -> "numericShadowBlankConflicts"
                    !reliable -> "numericShadowUncertain"
                    value == best.value -> "numericShadowAgreements"
                    else -> "numericShadowDisagreements"
                }, 1)
            }
        }
        if (!reliable || value == null) return
        if (best != null && best.value == value) {
            if (!ambiguous && !best.confirmed && best.timeMs != evidence.requestedTimeMs) {
                best.confirmed = true
                count("numericShadowLearned", 1)
            }
        } else {
            if (templates.size == MAX_TEMPLATES) templates.removeAt(0)
            templates += Template(bits, value, evidence.requestedTimeMs)
        }
    }

    private companion object {
        const val MAX_TEMPLATES = 24
        const val MAX_DISTANCE = 5
    }
}
