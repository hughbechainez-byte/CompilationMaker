package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveScanTest {
    private val digit = DigitEvidence(100, 100, 12, "12", .97f, "raw", DigitRecognitionStatus.PARSED, 10)
    private val result = DigitRecognition(12, "12", .97f, "adaptive-threshold", DigitRecognitionStatus.PARSED, 10)
    private val image = IntArray(16 * 16) { if (it % 5 == 0) -1 else -16777216 }
    private val events = mutableMapOf<String, Long>()

    private fun count(key: String, n: Long) { events[key] = (events[key] ?: 0) + n }

    @Test fun smallRoisKeepMoreExactRepetitionsUnderTheOriginalPixelBudget() {
        fun sequence(side: Int, slots: Int): Pair<List<Int?>, Int> {
            val cache = RoiRecognitionCache(slots)
            cache.bindReader("mediaCodec", true)
            var reads = 0
            val values = (0 until 32).map { n ->
                val value = n % 8 + 11
                val hit = cache.matchPixels(side, side, true) { it.fill(value) }
                val time = 1000L + 33 * n
                if (hit == null) {
                    reads++
                    cache.remember(digit.copy(parsedNumber = value, requestedTimeMs = time, actualFramePtsMs = time))
                    value
                } else {
                    assertTrue(hit.mayReuseRoi(true, time, time))
                    hit.atExactFrame(time, time).parsedNumber
                }
            }
            return values to reads
        }
        val baseline = sequence(32, 4)
        val adaptive = sequence(32, 16)
        assertEquals(baseline.first, adaptive.first)
        assertEquals(32, baseline.second)
        assertEquals(8, adaptive.second)
        assertEquals(baseline, sequence(256, 16))
    }

    @Test fun exactReadersRejectCoarseVotesShiftedPtsUncertainDigitsAndProviderChanges() {
        val cache = RoiRecognitionCache(16)
        fun lookup(reader: String, exact: Boolean): DigitEvidence? {
            cache.bindReader(reader, exact)
            return cache.matchPixels(16, 16, true) { image.copyInto(it) }
        }
        assertNull(lookup("retriever", false))
        cache.remember(digit)
        assertNull(lookup("retriever", true))
        cache.remember(digit)
        assertEquals(digit, lookup("retriever", true))
        assertNull(lookup("mediaCodec", true))
        assertNull(lookup("retriever", true))
        assertFalse(digit.copy(actualFramePtsMs = null).mayReuseRoi(true, 210, 210))
        assertFalse(digit.mayReuseRoi(true, 209, 210))
        for (v in listOf(6, 9)) assertFalse(digit.copy(parsedNumber = v).mayReuseRoi(false, null, 210))
        for (c in listOf(Float.NaN, .74f)) assertFalse(digit.copy(confidence = c).mayReuseRoi(true, 210, 210))
        for (status in DigitRecognitionStatus.values()) {
            val miss = digit.copy(status = status, parsedNumber = null)
            assertEquals(status == DigitRecognitionStatus.NO_TEXT, miss.mayReuseRoi(true, 210, 210))
        }
    }

    @Test fun localStrokeOrChangedBlankForcesFreshRecognition() {
        val base = IntArray(256) { 32 }
        val stroke = base.copyOf().also { it[102] = 255 }
        val noise = base.copyOf().also { it[101] = 33 }
        assertTrue(preOcrShouldSkip(base, stroke, false))
        assertFalse(stableCoarseThumb(base, stroke, blank = false))
        assertFalse(stableCoarseThumb(base, noise, blank = true))
        assertTrue(stableCoarseThumb(base, base.copyOf(), blank = true))
        assertTrue(stableCoarseThumb(base, noise, blank = false))
        assertFalse(digit.copy(branch = "verified-threshold").mayReuseRoi(true, 120, 120))
    }

    @Test fun thresholdRequiresSeparateObservationsFullPixelsAndPeriodicRefresh() {
        val memo = ThresholdMemo()
        fun match(pixels: IntArray = image) = memo.match(16, 16, pixels, "codec", true)
        for (t in listOf(10L, 10L, 20L)) {
            assertNull(match())
            memo.observe(t, result)
        }
        val changed = image.copyOf().also { it[it.lastIndex] = -16777216 }
        assertNull(match(changed))
        repeat(4) {
            assertEquals(result.copy(branch = "verified-threshold", elapsedMs = 0), match())
        }
        assertNull(match())
        memo.observe(30, result.copy(value = 99))
        repeat(5) {
            assertNull(match())
            memo.observe(40L + it, result)
        }
    }

    @Test fun thresholdDoesNotCrossDecoderResolutionOrScopeAndIgnoresScratchTail() {
        val memo = ThresholdMemo()
        val large = image + IntArray(200) { 123 }
        fun learn() {
            repeat(2) {
                assertNull(memo.match(16, 16, large, "retriever", true))
                memo.observe(it.toLong(), result)
            }
            assertEquals(12, memo.match(16, 16, image, "retriever", true)?.value)
        }
        learn()
        assertNull(memo.match(16, 16, large, "codec", true))
        learn()
        assertNull(memo.match(16, 16, large, "retriever", false))
        learn()
        assertNull(memo.match(32, 8, large, "retriever", true))
        learn()
        assertNull(memo.match(16, 16, large.also { it[4] = 123 }, "retriever", true))
        assertNull(memo.match(Int.MAX_VALUE, 16, image, "retriever", true))
        assertNull(memo.match(16, 17, image, "retriever", true))
        assertTrue(coarseLumaThumb(image, 16, 16).contentEquals(coarseLumaThumb(image + IntArray(16), 16, 16)))
    }

    @Test fun thresholdRejectsWeakOrAmbiguousVotesAndOnlyAcceptsTrueBlanks() {
        val blank = result.copy(value = null, status = DigitRecognitionStatus.NO_TEXT, confidence = 0f)
        for (candidate in listOf(result.copy(value = 6), result.copy(value = 9), result.copy(confidence = .89f),
            result.copy(branch = "raw"), blank.copy(status = DigitRecognitionStatus.NO_VALID_INTEGER),
            blank.copy(status = DigitRecognitionStatus.TIMEOUT), blank.copy(status = DigitRecognitionStatus.OCR_FAILURE),
            blank.copy(status = DigitRecognitionStatus.INVALID_FRAME), blank)
        ) {
            val memo = ThresholdMemo()
            repeat(2) {
                assertNull(memo.match(16, 16, image, "codec", false))
                memo.observe(it.toLong(), candidate)
            }
            val hit = memo.match(16, 16, image, "codec", false)
            assertEquals(candidate == blank, hit != null)
        }
    }

    @Test fun numericShadowScoresBeforeLearningAndSuppressesConflicts() {
        val shadow = NumericTemplateShadow()
        fun observe(t: Long, n: Int, reader: String = "codec", confidence: Float = .98f) {
            shadow.observe(16, 16, image, reader, true,
                digit.copy(requestedTimeMs = t, actualFramePtsMs = t, parsedNumber = n, confidence = confidence), ::count)
        }
        observe(1, 135)
        observe(1, 135)
        observe(2, 135, confidence = .89f)
        assertTrue(events.isEmpty())
        observe(3, 135)
        assertEquals(mapOf("numericShadowLearned" to 1L), events)
        observe(4, 135)
        observe(5, 12)
        observe(6, 12)
        assertEquals(2L, events["numericShadowPredictions"])
        assertEquals(1L, events["numericShadowAgreements"])
        assertEquals(1L, events["numericShadowDisagreements"])
        assertEquals(1L, events["numericShadowAmbiguous"])
        events.clear()
        observe(7, 12, "retriever")
        observe(8, 12)
        assertTrue(events.isEmpty())
    }

    @Test fun blankDisagreesWithAConfirmedTemplateWithoutTeachingItAnotherDigit() {
        val shadow = NumericTemplateShadow()
        for (t in 1L..2L) shadow.observe(16, 16, image, "codec", true,
            digit.copy(requestedTimeMs = t, actualFramePtsMs = t), ::count)
        shadow.observe(16, 16, image, "codec", true,
            digit.copy(parsedNumber = null, status = DigitRecognitionStatus.NO_TEXT), ::count)
        assertEquals(1L, events["numericShadowBlankChecks"])
        assertEquals(1L, events["numericShadowBlankConflicts"])
        assertEquals(1L, events["numericShadowLearned"])
    }

    @Test fun shadowDoesNotLearnSixNineFlatCropsOrShiftedReads() {
        for (v in listOf(6, 9, 100)) {
            val shadow = NumericTemplateShadow()
            for (t in 1L..3L) {
                val read = digit.copy(parsedNumber = v, requestedTimeMs = t, actualFramePtsMs = t)
                shadow.observe(16, 16, IntArray(256), "codec", true, read, ::count)
                shadow.observe(16, 16, image, "codec", true,
                    if (v == 100) read.copy(actualFramePtsMs = t + 1) else read, ::count)
            }
        }
        assertTrue(events.isEmpty())
    }

    @Test fun latencyReportsNearestRankWithIndependentBoundedBins() {
        val samples = ScanLatency()
        samples.record("timestampCacheHits", 99)
        assertTrue(samples.snapshot().isEmpty())
        samples.record("ocrRequestsStarted", 1)
        samples.record("ocrRequestsStarted", 1)
        samples.record("ocrRequestsCancelled", 1)
        samples.record("ocrWorkMs", 0)
        samples.record("ocrRequestsStarted", 1)
        samples.record("ocrWorkMs", 0)
        samples.record("ocrWorkMs", 0)
        for (i in 1L..20L) samples.record("ocrRawTaskMs", i)
        samples.record("ocrThresholdTaskMs", Long.MAX_VALUE)
        samples.record("frameFetchWorkMs", 0)
        val metrics = samples.snapshot()
        assertEquals(2L, metrics["peakActiveOcrRequests"])
        assertEquals(20L, metrics["ocrRawSamples"])
        assertEquals(10L, metrics["ocrRawP50Ms"])
        assertEquals(19L, metrics["ocrRawP95Ms"])
        assertEquals(5000L, metrics["ocrThresholdP95Ms"])
        assertEquals(1L, metrics["ocrThresholdOver5000Ms"])
        assertEquals(0L, metrics["frameFetchP50Ms"])
    }

    @Test fun overlapIsRestrictedToTheTwoSingleLaneIndexedPaths() {
        for (profile in ScanProfile.values()) {
            assertEquals(profile == ScanProfile.FAST || profile == ScanProfile.FAST_REUSE,
                allowCoarseLookahead(profile, true, 1))
            assertFalse(allowCoarseLookahead(profile, true, 2))
            assertFalse(allowCoarseLookahead(profile, false, 1))
        }
    }
}
