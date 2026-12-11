package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementScheduleTest {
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
    fun phasedForwardNeighborhoodKeepsOldBoundaryForFortyMonotonicTimelines() = runBlocking {
        for (firstTarget in 0..39) {
            val sampleTimes = (0..39).map { it * 33L }
            suspend fun runPhased(): Pair<Int?, List<Int>> {
                val seen = linkedMapOf<Int, Int?>()
                val uncached = ArrayList<Int>()
                suspend fun valueAt(index: Int): Int? {
                    if (seen.containsKey(index)) return seen[index]
                    uncached += index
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
                    val wasObserved = seen.containsKey(index)
                    valueAt(index)
                    if (!wasObserved) fillReads += index
                }
                assertTrue("fill must be ascending", fillReads.zipWithNext().all { it.first < it.second })

                while (low < high) {
                    val middle = low + (high - low) / 2
                    if (valueAt(middle) == 1) high = middle else low = middle + 1
                }
                val readsBeforeConfirmation = uncached.size
                val boundary = findFirstPersistentTargetIndex(
                    searchStart = maxOf(0, low - 6),
                    searchEnd = minOf(sampleTimes.lastIndex, low + 8),
                    sourceLastIndex = sampleTimes.lastIndex,
                    targetNumber = 1,
                    groupNegativeProbes = true,
                    valueAt = ::valueAt
                )
                assertEquals("confirmation must stay cache-only", readsBeforeConfirmation, uncached.size)
                return boundary to uncached
            }

            suspend fun runOld(): Int? {
                val observed = HashMap<Int, Int?>()
                suspend fun valueAt(index: Int): Int? = observed.getOrPut(index) { if (index >= firstTarget) 1 else 0 }
                var low = 0
                var high = sampleTimes.lastIndex
                while (low < high) {
                    val middle = low + (high - low) / 2
                    if (valueAt(middle) == 1) high = middle else low = middle + 1
                }
                return findFirstPersistentTargetIndex(
                    searchStart = maxOf(0, low - 6),
                    searchEnd = minOf(sampleTimes.lastIndex, low + 8),
                    sourceLastIndex = sampleTimes.lastIndex,
                    targetNumber = 1,
                    groupNegativeProbes = true,
                    valueAt = ::valueAt
                )
            }

            assertEquals("firstTarget=$firstTarget", runOld(), runPhased().first)
        }
    }
}
