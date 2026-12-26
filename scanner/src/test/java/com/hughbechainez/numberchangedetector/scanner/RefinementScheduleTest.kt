package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementScheduleTest {
    @Test fun denseFillDeferralIsIndependentOfFastOnlyOcrAndLookahead() {
        for (profile in ScanProfile.values()) {
            val eligible = profile == ScanProfile.FAST || profile == ScanProfile.FAST_REUSE
            assertEquals(eligible, canDeferDenseFill(profile, indexed = true, lanes = 1))
            assertFalse(canDeferDenseFill(profile, indexed = false, lanes = 1))
            assertFalse(canDeferDenseFill(profile, indexed = true, lanes = 2))
        }
        assertTrue(isDenseFillWindow(listOf(0L, 1L, 51L, 84L), 0..3))
        assertFalse(isDenseFillWindow(listOf(0L, 0L, 33L), 0..2))
        assertFalse(isDenseFillWindow(listOf(0L, 33L, 84L, 117L), 0..3))
        assertFalse(isDenseFillWindow(listOf(0L, 33L), 0..2))
    }

    @Test fun groupedReuseProbesKeepTheirFramesWithoutReadingTheEntireTail() = runBlocking {
        for (fps in listOf(30, 60)) {
            val times = (0..30 * fps).map { it * 1_000L / fps }
            var scheduledReads = 0
            var avoidedReads = 0
            // Exercise every boundary in the bracket, then force a wider
            // confirmation search with an isolated false start at the midpoint.
            val midpoint = times.lastIndex / 2
            for (scenario in 0..times.size) {
                val falseStart = scenario == times.size
                val start = if (falseStart) midpoint + 4 else scenario
                val observed = mutableSetOf<Int>()
                val decoded = mutableListOf<Int>()
                var scheduled = emptyList<Int>()
                var cursor = ForwardFillCursor(scheduled)
                val found = locateRefinedBoundary(
                    sampleCount = times.size,
                    sourceLastIndex = times.lastIndex,
                    groupNegativeProbes = true,
                    binaryShouldContinue = { lo, hi -> refinementBinaryShouldContinue(lo, hi, times) },
                    confirmationRanges = ::persistentConfirmationRanges,
                    betweenPasses = { lo, hi ->
                        val range = forwardFillRange(lo, hi, times.lastIndex)
                        assertTrue(isDenseFillWindow(times, range))
                        scheduled = range.filterNot { it in observed }
                        cursor = ForwardFillCursor(scheduled)
                    },
                    probe = { index ->
                        if (observed.add(index) && scheduled.isNotEmpty()) {
                            cursor.through(index) { decoded += it }
                            assertTrue(index in decoded)
                        }
                        if (index >= start || (falseStart && index == midpoint)) {
                            BoundaryRead.Target
                        } else {
                            BoundaryRead.NotTarget
                        }
                    }
                )
                assertEquals(start, found)
                assertEquals(scheduled.take(decoded.size), decoded)
                scheduledReads += scheduled.size
                avoidedReads += cursor.remaining
            }
            assertTrue("fps=$fps avoided=$avoidedReads scheduled=$scheduledReads", avoidedReads * 4 > scheduledReads)
        }
    }

    @Test fun deferredFillRetainsTheExactOrderedPrefixAndSupportsBackwardProbes() = runBlocking {
        val scheduled = (0..24).filterNot { it == 5 || it == 16 }
        val cursor = ForwardFillCursor(scheduled)
        val reads = mutableListOf<Int>()
        for (index in listOf(13, 9, 11, 10, 12, 14)) {
            cursor.through(index) { reads.add(it) }
            assertTrue(index in reads)
        }
        assertEquals(scheduled.filter { it <= 14 }, reads)
        assertEquals(9, cursor.remaining)
        assertEquals(24, cursor.lastPending)
        // A missing frame or an OCR retry drains the remainder exactly once.
        repeat(2) { cursor.through(Int.MAX_VALUE) { reads.add(it) } }
        assertEquals(scheduled, reads)
        assertEquals(0, cursor.remaining)
        assertEquals(null, cursor.lastPending)
    }

    @Test
    fun binaryStopRuleUsesFrameAndTimeGuardTogether() {
        assertFalse(refinementBinaryShouldContinue(5, 5, (0..20).map { it * 100L }))
        assertFalse(refinementBinaryShouldContinue(0, 14, (0..14).map { it * 33L }))
        assertFalse(refinementBinaryShouldContinue(0, 19, (0..19).map { it * 131L })) // 2,489 ms, 20 frames
        assertTrue(refinementBinaryShouldContinue(0, 19, (0..19).map { it * 132L })) // 2,508 ms, 20 frames
        assertFalse(refinementBinaryShouldContinue(0, 15, (0..15).map { it * 166L })) // 2,490 ms, 16 frames
        assertTrue(refinementBinaryShouldContinue(0, 15, (0..15).map { it * 167L })) // 2,505 ms, 16 frames

        val count20At2500 = (0..19).map { it * 2_500L / 19 }
        val count21At2500 = (0..20).map { it * 2_500L / 20 }
        val count20At2501 = (0..19).map { it * 2_501L / 19 }
        assertFalse(refinementBinaryShouldContinue(0, 19, count20At2500))
        assertTrue(refinementBinaryShouldContinue(0, 20, count21At2500))
        assertTrue(refinementBinaryShouldContinue(0, 19, count20At2501))
    }

    @Test
    fun forwardFillRangeIncludesConfirmationNeighborhoodWithinSourceBounds() {
        assertEquals(94..122, forwardFillRange(100, 114, 500))
        assertEquals(0..18, forwardFillRange(2, 10, 20))
    }

    @Test
    fun laneThresholdsKeepSmallCoarseScansOnTheWarmLane() {
        assertEquals(1, laneCountForCheckpoints(8, 3))
        assertEquals(3, laneCountForCheckpoints(9, 3))
        assertEquals(2, laneCountForBrackets(2, 3))
        assertEquals(3, laneCountForBrackets(4, 3))
    }

    @Test
    fun persistentConfirmationStartsNarrowAndFallsBackToNeighborhood() {
        assertEquals(listOf(20..22, 14..28), persistentConfirmationRanges(20, 100))
        assertEquals(listOf(0..2), persistentConfirmationRanges(0, 2))
    }

    @Test
    fun forwardFillRequiresDenseMedianSteps() {
        assertFalse(prefetchForwardFill((0..4).map { it * 500L }, 0..4))
        assertTrue(prefetchForwardFill((0..4).map { it * 33L }, 0..4))
        assertFalse(prefetchForwardFill(listOf(0L), 0..0))
    }

    @Test
    fun aggressiveNoTextBecomesAReusableCoarseCacheHit() {
        assertFalse(coarseCacheHits(null, aggressive = true, aggressiveSatisfied = false))
        assertTrue(coarseCacheHits(null, aggressive = true, aggressiveSatisfied = true))
        assertTrue(coarseCacheHits(null, aggressive = false, aggressiveSatisfied = false))
        assertTrue(coarseCacheHits(7, aggressive = true, aggressiveSatisfied = false))
    }

    @Test
    fun phasedForwardNeighborhoodKeepsOldBoundaryForFortyMonotonicTimelines() = runBlocking {
        for (firstTarget in 0..39) {
            val sampleTimes = (0..39).map { it * 33L }
            suspend fun runPhased(): Triple<Int?, Int, Int> {
                val seen = linkedMapOf<Int, Int?>()
                val prefetched = HashSet<Int>()
                val ocrReads = ArrayList<Int>()
                val decodeReads = ArrayList<Int>()
                suspend fun valueAt(index: Int): Int? {
                    if (seen.containsKey(index)) return seen[index]
                    if (!prefetched.remove(index)) decodeReads += index
                    ocrReads += index
                    return (if (index >= firstTarget) 1 else 0).also { seen[index] = it }
                }
                var low = 0
                var high = sampleTimes.lastIndex
                while (refinementBinaryShouldContinue(low, high, sampleTimes)) {
                    val middle = low + (high - low) / 2
                    if (valueAt(middle) == 1) high = middle else low = middle + 1
                }
                val fillWindow = forwardFillRange(low, high, sampleTimes.lastIndex)
                val fillReads = ArrayList<Int>()
                for (index in fillWindow) {
                    if (seen.containsKey(index) || prefetched.contains(index)) continue
                    decodeReads += index
                    prefetched += index
                    fillReads += index
                }
                assertTrue("fill must be ascending", fillReads.zipWithNext().all { it.first < it.second })

                val decodeCountAfterFill = decodeReads.size
                while (low < high) {
                    val middle = low + (high - low) / 2
                    if (valueAt(middle) == 1) high = middle else low = middle + 1
                }
                val ocrCountBeforeConfirmation = ocrReads.size
                val boundary = findFirstPersistentTargetIndex(
                    searchStart = maxOf(0, low - 6),
                    searchEnd = minOf(sampleTimes.lastIndex, low + 8),
                    sourceLastIndex = sampleTimes.lastIndex,
                    targetNumber = 1,
                    groupNegativeProbes = true,
                    valueAt = ::valueAt
                )
                assertEquals("Phase C must use prefetched frames", decodeCountAfterFill, decodeReads.size)
                assertEquals("confirmation must stay cache-only", decodeCountAfterFill, decodeReads.size)
                return Triple(boundary, ocrReads.size, ocrCountBeforeConfirmation)
            }

            suspend fun runOld(): Pair<Int?, Int> {
                val observed = HashMap<Int, Int?>()
                var ocrCount = 0
                suspend fun valueAt(index: Int): Int? = observed.getOrPut(index) {
                    ocrCount += 1
                    if (index >= firstTarget) 1 else 0
                }
                var low = 0
                var high = sampleTimes.lastIndex
                while (low < high) {
                    val middle = low + (high - low) / 2
                    if (valueAt(middle) == 1) high = middle else low = middle + 1
                }
                val boundary = findFirstPersistentTargetIndex(
                    searchStart = maxOf(0, low - 6),
                    searchEnd = minOf(sampleTimes.lastIndex, low + 8),
                    sourceLastIndex = sampleTimes.lastIndex,
                    targetNumber = 1,
                    groupNegativeProbes = true,
                    valueAt = ::valueAt
                )
                return boundary to ocrCount
            }

            val old = runOld()
            val phased = runPhased()
            assertEquals("firstTarget=$firstTarget", old.first, phased.first)
            assertTrue("firstTarget=$firstTarget OCR must not increase", phased.second <= old.second)
        }
    }
}
