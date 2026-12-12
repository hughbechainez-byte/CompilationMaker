package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HybridConcatPlanTest {
    private val segments = listOf(
        SegmentWindow(0L, 40_000L),
        SegmentWindow(80_000L, 120_000L),
        SegmentWindow(160_000L, 200_000L)
    )

    @Test
    fun plansOrderedClipFilesForTwoAndTenSegments() {
        val two = planHybridConcat(segments.take(2))!!
        assertEquals(listOf("clip-00.mp4", "clip-01.mp4"), two.map { it.fileName })
        val ten = planHybridConcat((0 until 10).map { SegmentWindow(it * 2_000L, it * 2_000L + 1_000L) })!!
        assertEquals(10, ten.size)
        assertEquals("clip-09.mp4", ten.last().fileName)
    }

    @Test
    fun invalidOrSingleSegmentDoesNotPlanHybridConcat() {
        assertNull(planHybridConcat(segments.take(1)))
        assertNull(planHybridConcat(listOf(SegmentWindow(10L, 10L), segments[1])))
        assertNull(planHybridConcat(listOf(SegmentWindow(-1L, 10L), segments[1])))
    }

    @Test
    fun eventSequencesMatchSuccessAndFailureStages() {
        assertEquals(
            listOf(
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_concat_completed"
            ),
            hybridEvents(3, HybridStop.Success)
        )
        assertEquals(
            listOf(
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_multi_fallback"
            ),
            hybridEvents(3, HybridStop.ClipFailure, failedIndex = 1)
        )
        assertEquals(
            listOf(
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_multi_fallback"
            ),
            hybridEvents(3, HybridStop.DurationFailure)
        )
        assertEquals(
            listOf(
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_clip_started", "hybrid_clip_completed",
                "hybrid_multi_fallback"
            ),
            hybridEvents(3, HybridStop.ConcatFailure)
        )
        assertEquals(
            listOf("hybrid_clip_started", "hybrid_clip_completed", "hybrid_clip_started"),
            hybridEvents(3, HybridStop.Cancelled, failedIndex = 1)
        )
    }

    @Test
    fun cleanupKeepsOnlyTempsOnSuccess() {
        val temps = listOf("clip-00.mp4", "clip-01.mp4")
        assertEquals(temps, filesToDelete(temps, HybridStop.Success, "output.mp4"))
        assertEquals(temps + "output.mp4", filesToDelete(temps, HybridStop.ConcatFailure, "output.mp4"))
        assertEquals(temps + "output.mp4", filesToDelete(temps, HybridStop.Cancelled, "output.mp4"))
    }
}
