package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Test

class TurboShadowCoverageTest {
    private fun window(start: Long, end: Long, reason: TurboShadowReason = TurboShadowReason.UNRESOLVED) =
        TurboShadowCandidate(start, end, reason)

    @Test fun mergesUnsortedOverlappingAndAdjacentWindowsWithoutDoubleCountingReasons() {
        val inputs = listOf(window(30, 40), window(10, 20), window(16, 30),
            window(10, 20, TurboShadowReason.NON_SEQUENTIAL), window(50, 60))
        assertEquals(TurboShadowCoverage(5, 2, 40, false), summarizeTurboShadowCoverage(inputs, 75, false))
    }

    @Test fun globalInsufficiencyRemainsVisibleEvenWithValidLocalWindows() {
        assertEquals(TurboShadowCoverage(1, 1, 20, true),
            summarizeTurboShadowCoverage(listOf(window(0, 20)), 75, true))
        assertEquals(TurboShadowCoverage(0, 0, 0, true),
            summarizeTurboShadowCoverage(emptyList(), 75, false))
    }

    @Test fun rejectsInvalidIntervalsInsteadOfSilentlyClamping() {
        val inputs = listOf(window(-1, 4), window(9, 8), window(12, 12), window(30, 76), window(65, 75))
        assertEquals(TurboShadowCoverage(5, 1, 10, true), summarizeTurboShadowCoverage(inputs, 75, false))
    }

    @Test fun capsWorkAndRecordsTruncation() {
        val inputs = List(65) { window(it * 2L, it * 2L + 1) }
        assertEquals(TurboShadowCoverage(64, 64, 64, false),
            summarizeTurboShadowCoverage(inputs.take(64), 200, false))
        assertEquals(TurboShadowCoverage(64, 64, 64, true), summarizeTurboShadowCoverage(inputs, 200, false))
    }

    @Test fun disjointTotalsCannotOverflowLongDuration() {
        val inputs = listOf(window(0, 5), window(6, Long.MAX_VALUE))
        assertEquals(TurboShadowCoverage(2, 2, Long.MAX_VALUE - 1, false),
            summarizeTurboShadowCoverage(inputs, Long.MAX_VALUE, false))
    }
}
