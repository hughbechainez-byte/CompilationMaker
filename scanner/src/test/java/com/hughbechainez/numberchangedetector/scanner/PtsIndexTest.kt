package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PtsIndexTest {

    @Test
    fun scanDoesNotBuildPtsIndex() {
        assertFalse(scanBuildsPtsIndex())
    }

    @Test
    fun completeIndexRangeMatchesLinearFilter() {
        val index = PtsIndex(
            stamps = (0 until 100).map { SampleStamp(it * 100L, it % 10 == 0) },
            complete = true
        )

        assertEquals(
            index.stamps.filter { it.ptsMs in 1_000L..5_000L }.map { it.ptsMs },
            presentationTimesFromIndex(index, 1_000L, 5_000L)
        )
    }

    @Test
    fun syncQueriesUseExactIndexedStamps() {
        val index = PtsIndex(
            stamps = listOf(
                SampleStamp(0L, true),
                SampleStamp(1_000L, true),
                SampleStamp(2_000L, false),
                SampleStamp(5_000L, true)
            ),
            complete = true
        )

        assertEquals(1_000L, previousSyncMs(index, 1_500L))
        assertEquals(5_000L, nextSyncMs(index, 2_500L))
        assertNull(previousSyncMs(index, -1L))
        assertNull(nextSyncMs(index, 6_000L))
    }

    @Test
    fun clipEdgesRequireCompleteExactSyncEndpoints() {
        val complete = PtsIndex(
            stamps = listOf(SampleStamp(1_000L, true), SampleStamp(5_000L, true)),
            complete = true
        )
        val partial = complete.copy(complete = false)

        assertTrue(clipEdgesAreSync(complete, 1_000L, 5_000L))
        assertFalse(clipEdgesAreSync(complete, 1_000L, 4_999L))
        assertFalse(clipEdgesAreSync(partial, 1_000L, 5_000L))
    }

    @Test
    fun duplicatePtsCollapseAndPreserveSyncBit() {
        val stamps = mutableListOf<SampleStamp>()

        appendPtsStamp(stamps, SampleStamp(1_000L, false))
        appendPtsStamp(stamps, SampleStamp(1_000L, true))
        appendPtsStamp(stamps, SampleStamp(2_000L, false))

        assertEquals(
            listOf(SampleStamp(1_000L, true), SampleStamp(2_000L, false)),
            stamps
        )
    }

    @Test
    fun completeIndexRangeIsTheNoSeekLookupPath() {
        val index = PtsIndex(
            stamps = listOf(
                SampleStamp(10_000L, true),
                SampleStamp(10_040L, false),
                SampleStamp(10_080L, false)
            ),
            complete = true
        )
        var seekCount = 0

        val result = if (index.complete && 10_080L <= index.stamps.last().ptsMs) {
            presentationTimesFromIndex(index, 10_000L, 10_080L)
        } else {
            seekCount++
            emptyList()
        }

        assertEquals(0, seekCount)
        assertEquals(listOf(10_000L, 10_040L, 10_080L), result)
    }
}
