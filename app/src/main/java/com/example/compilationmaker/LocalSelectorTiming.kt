package com.example.compilationmaker

internal const val CURRENT_TIMING_EPOCH = 1

internal fun PerformanceHistoryEntry.hasComparableTiming(epoch: Int = CURRENT_TIMING_EPOCH): Boolean =
    timingEpoch == epoch && workload.hasComparableMedia &&
        workload.quality != null && workload.format != null && workload.transitionStyle != null &&
        workload.clipDurationBucket != null && workload.clipCountBucket != null &&
        scanMs > 0 && exportMs > 0 && totalMs > 0

internal fun localTimingOrder(
    entries: List<PerformanceHistoryEntry>,
    metric: (PerformanceHistoryEntry) -> Long,
    key: (PerformanceHistoryEntry) -> String
): Map<String, Long> = entries.groupBy(key).mapValues { (_, group) ->
    val ordered = group.map(metric).sorted()
    val upper = ordered[ordered.size / 2]
    val lower = ordered[(ordered.size - 1) / 2]
    lower + (upper - lower) / 2
}

internal fun localTimingLabel(key: String, label: String, used: Set<String>, times: Map<String, Long>, sampleCounts: Map<String, Int> = emptyMap()): String {
    val median = times[key]
    return when {
        median != null -> "$label · ${friendlyTiming(median)} median" +
            (sampleCounts[key]?.let { " ($it ${if (it == 1) "run" else "runs"})" } ?: "")
        key in used -> "$label · No comparable runs"
        else -> "$label · Not used yet"
    }
}

internal fun friendlyTiming(ms: Long): String {
    val seconds = ms / 1_000
    val hours = seconds / 3_600
    val minutes = seconds % 3_600 / 60
    val secondsLeft = seconds % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m ${secondsLeft}s"
        minutes > 0 -> "${minutes}m ${secondsLeft}s"
        else -> "${seconds}.${ms % 1_000 / 100}s"
    }
}

internal fun comparableDuration(a: Long?, b: Long?): Boolean {
    if (a == null || b == null || a <= 0 || b <= 0) return false
    val larger = maxOf(a, b)
    val smaller = minOf(a, b)
    return larger - smaller <= smaller / 10
}

internal fun comparableTimingWorkloads(a: PerformanceWorkload, b: PerformanceWorkload): Boolean =
    comparableDuration(a.inputDurationMs, b.inputDurationMs) &&
        a.copy(inputDurationMs = null) == b.copy(inputDurationMs = null)

internal fun comparableTimingRuns(a: PerformanceHistoryEntry, b: PerformanceHistoryEntry): Boolean =
    a.batch == b.batch && a.refinementLaneLimit == b.refinementLaneLimit &&
        a.concurrentJobsAtStart == b.concurrentJobsAtStart &&
        comparableDuration(a.outputDurationMs, b.outputDurationMs)
/** A null refinement limit means the normal automatic lane policy, not missing history. */
internal fun isEligibleLocalTiming(entry: PerformanceHistoryEntry, selectedBatch: Boolean?): Boolean =
    entry.hasComparableTiming() && (selectedBatch == null || entry.batch == selectedBatch) &&
        entry.concurrentJobsAtStart == 1 && entry.inputDurationMs != null &&
        entry.outputDurationMs != null && entry.workload.roiKey != null
