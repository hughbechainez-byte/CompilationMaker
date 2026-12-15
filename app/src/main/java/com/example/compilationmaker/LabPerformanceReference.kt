package com.example.compilationmaker

internal data class LabTimingContext(val workload: String, val device: String, val version: String)
internal data class LabTiming(val optionId: String, val context: LabTimingContext, val medianMs: Long, val runs: Int)
internal data class LabReference(val context: LabTimingContext, val winners: Set<String>, val medianMs: Long)

private const val MIN_LAB_RUNS = 3

/** Lab figures are informational only and intentionally separate from personal ordering. */
internal fun selectLabReference(
    optionIds: Set<String>,
    context: LabTimingContext,
    timings: List<LabTiming>
): LabReference? {
    if (optionIds.size < 2 ||
        listOf(context.workload, context.device, context.version).any { it.isBlank() }) return null
    val rows = timings.filter { it.context == context && it.optionId in optionIds }
    if (rows.size != optionIds.size || rows.map { it.optionId }.toSet() != optionIds ||
        rows.any { it.medianMs <= 0 || it.runs < MIN_LAB_RUNS }) return null
    val fastest = rows.minOf { it.medianMs }
    return LabReference(context, rows.filter { it.medianMs == fastest }.map { it.optionId }.toSet(), fastest)
}

internal fun formatLabReference(reference: LabReference?, labelFor: (String) -> String): String {
    if (reference == null) return "Lab reference: No comparable results yet"
    val options = reference.winners.sorted().joinToString(", ", transform = labelFor)
    val result = if (reference.winners.size > 1) "Fastest tie: $options" else "Fastest: $options"
    val (workload, device, version) = reference.context
    val elapsed = if (reference.medianMs < 1_000) reference.medianMs.toString() + " ms" else friendlyTiming(reference.medianMs)
    return "Lab reference · $result, $elapsed median · $workload · $device · $version"
}
/** Three interleaved measured runs per profile; lab data never enters user history. */
internal val ordinaryScanLabReference: LabReference? = run {
    val context = LabTimingContext("130s input; scan + export (3 runs)", "Android 15 emulator", "0.17.85")
    val rows = listOf(
        LabTiming("FAST", context, 9050L, 3),
        LabTiming("FAST_REUSE", context, 8749L, 3),
        LabTiming("FAST_TURBO_45", context, 9265L, 3),
        LabTiming("HYPER_15", context, 13907L, 3),
        LabTiming("HYPER_10", context, 8993L, 3),
    )
    selectLabReference(rows.map { it.optionId }.toSet(), context, rows)
}
/** Same source and two 10s windows. A faster request is not a different actual route. */
internal fun ordinaryExportLabNote(): String =
    "Lab export reference (two 10s clips, Android 15 emulator): " +
    "Standard " + friendlyTiming(2714L) + "; Fast copy requested " + friendlyTiming(2565L) +
    " (used standard transcoding); Hybrid " + friendlyTiming(3243L) +
    " (mixed path; output differed from Standard). No separate fastest matching export route was proven."
