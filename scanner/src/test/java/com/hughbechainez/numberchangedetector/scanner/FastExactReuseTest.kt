package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastExactReuseTest {
    private val cache = RoiRecognitionCache()
    private val parsed = DigitEvidence(
        requestedTimeMs = 1_000L, actualFramePtsMs = 1_000L, parsedNumber = 3, rawText = "03",
        confidence = 0.82f, branch = "adaptive-threshold", status = DigitRecognitionStatus.PARSED,
        elapsedMs = 17L
    )

    private fun pixels(last: Int, w: Int = 2, h: Int = 2, aggressive: Boolean = true) =
        cache.matchPixels(w, h, aggressive) { intArrayOf(1, 2, 3, last).copyInto(it) }

    @Test fun usesEveryPixelAndRetainsRecognitionProvenanceWithTheCurrentPts() {
        assertNull(pixels(4))
        cache.remember(parsed)
        assertNull(pixels(5))
        val hit = requireNotNull(pixels(4))
        assertEquals(parsed.copy(requestedTimeMs = 1_017, actualFramePtsMs = 1_017, elapsedMs = 0),
            hit.atExactFrame(1_017, 1_017))
        assertEquals(1_000L, hit.actualFramePtsMs)
        assertNull(pixels(4, w = 4, h = 1))
        cache.remember(parsed)
        assertNull(pixels(4, w = 4, h = 1, aggressive = false))
    }

    @Test fun boundsMemoryAndDoesNotCrossRecognitionLanes() {
        for (pixel in 1..5) {
            assertNull(pixels(pixel))
            cache.remember(parsed)
        }
        assertNull(pixels(1))
        assertEquals(parsed, pixels(2))
        assertNull(cache.matchPixels(257, 256, true) { error("Oversize input was read") })
        assertNull(RoiRecognitionCache().matchPixels(2, 2, true) { intArrayOf(1, 2, 3, 2).copyInto(it) })
    }

    @Test fun neverMemoizesAnErrorCoarseVoteMismatchedTimestampOrUncertainDigit() {
        assertTrue(parsed.canMemoizeFastExact())
        for (status in DigitRecognitionStatus.values().filterNot { it == DigitRecognitionStatus.PARSED }) {
            assertFalse(parsed.copy(status = status).canMemoizeFastExact())
        }
        assertFalse(parsed.copy(parsedNumber = null).canMemoizeFastExact())
        assertFalse(parsed.copy(actualFramePtsMs = null).canMemoizeFastExact())
        assertFalse(parsed.copy(actualFramePtsMs = 999).canMemoizeFastExact())
        assertFalse(parsed.copy(confidence = 0.64f).canMemoizeFastExact())
        assertFalse(parsed.copy(parsedNumber = 6).canMemoizeFastExact())
        assertFalse(parsed.copy(parsedNumber = 9).canMemoizeFastExact())
    }

    @Test fun sixNineTelemetrySeparatesAJumpFromAmbiguousBoundaryEvidence() {
        assertTrue(isSixNineJump(5, 9))
        assertTrue(isSixNineJump(9, 6))
        assertTrue(isSixNineJump(6, 8))
        assertFalse(isSixNineJump(null, 6))
        assertFalse(isSixNineJump(5, 6))
        assertFalse(isSixNineJump(9, 10))
        assertFalse(isSixNineJump(3, 5))
        val uncertain = parsed.copy(parsedNumber = 9, topologyDecision = SixNineDecision.AMBIGUOUS.name)
        val mark = TransitionMark(1_000L, 1_000L, 5, 9, 0.82f, evidence = listOf(uncertain))
        assertTrue(mark.hasAmbiguousSixNineEvidence())
        assertFalse(mark.copy(actualFramePtsMs = 1_033L).hasAmbiguousSixNineEvidence())
        assertFalse(mark.copy(toNumber = 6).hasAmbiguousSixNineEvidence())
        assertFalse(mark.copy(evidence = listOf(uncertain.copy(topologyDecision = "NINE")))
            .hasAmbiguousSixNineEvidence())
    }
}
