package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPerformanceHistoryTest {
    private val base = PerformanceWorkload(3, 2, 1, "video/avc", "audio/mp4a-latm",
        "Medium", "Mp4", "Instant", false, false, false, 2, 1)

    @Test fun hourCaptureDoesNotCompareWithShortClip() {
        assertEquals(3, PerformanceHistoryBuckets.inputDuration(3_600_000))
        assertEquals(3, PerformanceHistoryBuckets.inputDuration(2_940_000))
        assertEquals(0, PerformanceHistoryBuckets.inputDuration(50_000))
        assertNull(PerformanceHistoryBuckets.inputDuration(null))
        assertTrue(base.hasComparableMedia)
        assertFalse(base.copy(audioCodec = null).hasComparableMedia)
    }

    @Test fun bucketsDoNotDependOnOrientationAndHandleMissingFps() {
        assertEquals(PerformanceHistoryBuckets.resolution(1920, 1080), PerformanceHistoryBuckets.resolution(1080, 1920))
        assertEquals(1, PerformanceHistoryBuckets.frameRate(29.97))
        assertEquals(2, PerformanceHistoryBuckets.frameRate(59.94))
        assertNull(PerformanceHistoryBuckets.frameRate(Double.NaN))
        assertNull(PerformanceHistoryBuckets.resolution(0, 1080))
    }

    @Test fun roiKeyUsesExactNormalizedFloatGeometry() {
        val a = ScanWindow(0f, .14f, .25f, .4f)
        assertEquals(PerformanceHistoryBuckets.roiKey(a), PerformanceHistoryBuckets.roiKey(a.copy(xPercent = -0f)))
        assertTrue(PerformanceHistoryBuckets.roiKey(a) != PerformanceHistoryBuckets.roiKey(a.copy(yPercent = .141f)))
        assertNull(PerformanceHistoryBuckets.roiKey(a.copy(heightPercent = Float.NaN)))
    }

    @Test fun rawDurationsAreRetainedAndTimingEpochDoesNotDependOnAppVersion() {
        val first = PerformanceHistoryEntry("id", "FAST", base.copy(inputDurationMs = 3_600_000), 10, 20, 30,
            "transcoded", 90, 1, outputDurationMs = 120_000, batch = true,
            refinementLaneLimit = 1, concurrentJobsAtStart = 2)
        val upgraded = first.copy(versionCode = 91)
        assertEquals(first.timingEpoch, upgraded.timingEpoch)
        assertEquals(3_600_000L, upgraded.inputDurationMs)
        assertEquals(120_000L, upgraded.outputDurationMs)
        assertTrue(upgraded.batch)
    }

    @Test fun localRetentionPreservesOneIndependentSamplePerExecution() {
        fun row(id: String, timestamp: Long) = PerformanceHistoryEntry(
            id, "FAST", base, 10, 20, 30, "transcoded", 90, timestamp
        )
        val rows = listOf(row("batch-child-2", 4), row("batch-child-1", 2),
            row("batch-child-2", 5), row("single", 6), row("old", 1))
        val bounded = PerformanceHistoryBuckets.bounded(rows, 3)
        assertEquals(listOf("single", "batch-child-2", "batch-child-1"), bounded.map { it.executionId })
        assertEquals(listOf(6L, 4L, 2L), bounded.map { it.completedAtMs })
    }
}