package com.hughbechainez.numberchangedetector.scanner

internal enum class TurboShadowReason { UNRESOLVED, NON_SEQUENTIAL }

internal data class TurboShadowCandidate(val startMs: Long, val endMs: Long, val reason: TurboShadowReason)

internal data class TurboShadowCoverage(
    val candidateCount: Int,
    val windowCount: Int,
    val coveredMs: Long,
    val incomplete: Boolean
)

internal const val TURBO_SHADOW_CANDIDATE_LIMIT = 64

/**
 * Counts the union of half-open candidate windows, not proven video coverage.
 * Incomplete input may still provide useful diagnostic bounds; it never grants permission
 * to skip the standard fallback. A caller truncating input must retain a size-65 sentinel.
 */
internal fun summarizeTurboShadowCoverage(
    candidates: List<TurboShadowCandidate>,
    durationMs: Long,
    insufficientEvidence: Boolean
): TurboShadowCoverage {
    var incomplete = insufficientEvidence || durationMs <= 0L ||
        candidates.isEmpty() || candidates.size > TURBO_SHADOW_CANDIDATE_LIMIT
    val candidateCount = minOf(candidates.size, TURBO_SHADOW_CANDIDATE_LIMIT)
    val valid = candidates.take(candidateCount).filter {
        val usable = it.startMs >= 0L && it.startMs < it.endMs && it.endMs <= durationMs
        if (!usable) incomplete = true
        usable
    }.sortedBy { it.startMs }

    var windows = 0
    var coveredMs = 0L
    var start = 0L
    var end = 0L
    for (candidate in valid) {
        if (windows == 0 || candidate.startMs > end) {
            if (windows != 0) coveredMs += end - start
            windows++
            start = candidate.startMs
            end = candidate.endMs
        } else {
            end = maxOf(end, candidate.endMs)
        }
    }
    if (windows != 0) coveredMs += end - start
    return TurboShadowCoverage(candidateCount, windows, coveredMs, incomplete)
}
