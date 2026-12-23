package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementScheduleTest {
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
