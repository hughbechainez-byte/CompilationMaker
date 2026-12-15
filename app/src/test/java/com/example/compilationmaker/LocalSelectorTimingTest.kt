package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSelectorTimingTest {
    private val workload = PerformanceWorkload(3, 1, 2, "avc", "aac",
        "Medium", "Mp4", "Instant", false, false, false, 1, 2)
    private fun entry(profile: String, total: Long) = PerformanceHistoryEntry(
        "fixture", profile, workload, total - 10, 10, total, null, 91, 100
    )

    @Test fun reportsMedianAndDistinguishesUsedButIncomparable() {
        val rows = listOf(entry("FAST", 50), entry("FAST", 80), entry("FAST", 63), entry("TURBO", 21))
        val times = localTimingOrder(rows, { it.totalMs }, { it.profileId })
        assertEquals(mapOf("FAST" to 63L, "TURBO" to 21L), times)
        assertEquals("Hyper · No comparable runs", localTimingLabel("HYPER", "Hyper", setOf("HYPER"), times))
        assertEquals("Hyper · Not used yet", localTimingLabel("HYPER", "Hyper", emptySet(), times))
    }

    @Test fun retainsPriorAppVersionsButExcludesOtherEpochsAndMissingMetadata() {
        val row = entry("FAST", 50)
        assertTrue(row.hasComparableTiming())
        assertTrue(row.copy(versionCode = 92).hasComparableTiming())
        assertFalse(row.copy(timingEpoch = CURRENT_TIMING_EPOCH + 1).hasComparableTiming())
        assertFalse(row.copy(workload = workload.copy(frameRateBucket = null)).hasComparableTiming())
        assertFalse(row.copy(workload = workload.copy(clipCountBucket = null)).hasComparableTiming())
    }

    @Test fun durationToleranceAndDisplayUnitsArePractical() {
        assertTrue(comparableDuration(3_600_000, 3_960_000))
        assertFalse(comparableDuration(3_600_000, 3_960_001))
        assertFalse(comparableDuration(null, 50))
        assertEquals("1h 0m 0s", friendlyTiming(3_600_000))
        assertEquals("2m 3s", friendlyTiming(123_456))
        assertEquals("1.5s", friendlyTiming(1_560))
    }

    @Test fun automaticLaneHistoryCanRankButSingleAndBatchStaySeparate() {
        val normal = entry("FAST", 50).copy(
            workload = workload.copy(inputDurationMs = 3_600_000, roiKey = "default"),
            outputDurationMs = 85_000, batch = false, refinementLaneLimit = null, concurrentJobsAtStart = 1
        )
        val batch = normal.copy(batch = true)
        assertTrue(isEligibleLocalTiming(normal, false))
        assertTrue(isEligibleLocalTiming(batch, true))
        assertFalse(isEligibleLocalTiming(batch, false))
        assertFalse(comparableTimingRuns(normal, batch))
        assertFalse(isEligibleLocalTiming(batch.copy(concurrentJobsAtStart = 2), true))
    }
}
