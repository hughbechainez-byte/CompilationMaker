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

    @Test fun excludesPriorVersionsAndMissingWorkloadMetadata() {
        val row = entry("FAST", 50)
        assertTrue(row.hasComparableTiming(91))
        assertFalse(row.hasComparableTiming(92))
        assertFalse(row.copy(workload = workload.copy(frameRateBucket = null)).hasComparableTiming(91))
        assertFalse(row.copy(workload = workload.copy(clipCountBucket = null)).hasComparableTiming(91))
    }
}
