package com.example.compilationmaker

internal fun PerformanceHistoryEntry.hasComparableTiming(versionCode: Int): Boolean =
    this.versionCode == versionCode && workload.hasComparableMedia &&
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

internal fun localTimingLabel(key: String, label: String, used: Set<String>, times: Map<String, Long>): String {
    val median = times[key]
    return when {
        median != null -> "$label · ${median} ms median"
        key in used -> "$label · No comparable runs"
        else -> "$label · Not used yet"
    }
}
