package com.hughbechainez.numberchangedetector.scanner

private const val PROBE_LIMIT = 6

/** A read error, a stationary counter or an unconfirmed candidate is not an unreadable ROI. */
internal fun unreadableProbeTimes(
    profile: ScanProfile,
    targetWidth: Int,
    retryWidth: Int,
    coarse: List<StatePoint>
): List<Long> {
    if (profile != ScanProfile.FAST_REUSE || retryWidth <= targetWidth || coarse.size < 2) return emptyList()
    if (!coarse.all {
            it.value == null && it.evidence?.parsedNumber == null &&
                (it.evidence?.status == DigitRecognitionStatus.NO_TEXT ||
                    it.evidence?.status == DigitRecognitionStatus.NO_VALID_INTEGER)
        }) return emptyList()

    // Sample the same grid as the safety pass, so no successful probe needs another inference.
    val samples = minOf(coarse.size, PROBE_LIMIT)
    return List(samples) { index ->
        coarse[(index.toLong() * coarse.lastIndex / (samples - 1)).toInt()].timeMs
    }
}

private fun DigitEvidence.strongCounterRead(): Boolean =
    status == DigitRecognitionStatus.PARSED && confidence in 0.75f..1f && when (parsedNumber) {
        null -> false
        6 -> topologyDecision == SixNineDecision.SIX.name
        9 -> topologyDecision == SixNineDecision.NINE.name
        else -> true
    }

/** A probe can authorize a full scan, never a cut. Distant checkpoints may skip numbers. */
internal fun supportsCounterRetry(probes: List<DigitEvidence>): Boolean {
    val reads = probes.filter { it.strongCounterRead() }
    return reads.zipWithNext().any { (a, b) ->
        b.requestedTimeMs > a.requestedTimeMs && b.parsedNumber!! > a.parsedNumber!!
    }
}

/** A recovered scan must show a real change, not just one isolated first-state mark.
 * Require matching, independent PTS reads even at the last sample of a bracket. */
internal fun confirmedCounterRecovery(brackets: List<TransitionBracket>, marks: List<TransitionMark>): Boolean =
    marks.size == brackets.size && marks.any { it.fromNumber != null } && marks.zip(brackets).all { (mark, bracket) ->
        mark.fromNumber == bracket.fromNumber && mark.toNumber == bracket.toNumber &&
            mark.actualFramePtsMs in bracket.startMs..bracket.endMs &&
            mark.evidence.any { it.supportsMark(mark) && it.actualFramePtsMs == mark.actualFramePtsMs } &&
            mark.evidence.any { it.supportsMark(mark) && it.requestedTimeMs > mark.actualFramePtsMs }
    }

private fun DigitEvidence.supportsMark(mark: TransitionMark): Boolean =
    parsedNumber == mark.toNumber && actualFramePtsMs == requestedTimeMs && strongCounterRead()
