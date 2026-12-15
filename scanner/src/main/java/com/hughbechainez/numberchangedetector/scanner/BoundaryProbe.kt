package com.hughbechainez.numberchangedetector.scanner

internal const val BOUNDARY_OCR_ATTEMPTS = 2

internal enum class BoundaryRead {
    Target,
    NotTarget
}

/** TIMEOUT and OCR_FAILURE stay inconclusive. Every other status is a real read. */
internal fun classifyBoundaryRead(
    status: DigitRecognitionStatus,
    value: Int?,
    target: Int
): BoundaryRead? {
    if (status == DigitRecognitionStatus.TIMEOUT || status == DigitRecognitionStatus.OCR_FAILURE) {
        return null
    }
    return if (value == target) BoundaryRead.Target else BoundaryRead.NotTarget
}

/** Exact-PTS retries must not stick a failure in the timestamp cache. */
internal fun exactProbeCacheable(status: DigitRecognitionStatus): Boolean =
    status != DigitRecognitionStatus.TIMEOUT && status != DigitRecognitionStatus.OCR_FAILURE

internal suspend fun resolveBoundaryRead(
    maxAttempts: Int = BOUNDARY_OCR_ATTEMPTS,
    target: Int,
    read: suspend (attempt: Int) -> Pair<DigitRecognitionStatus, Int?>
): BoundaryRead? {
    require(maxAttempts > 0)
    repeat(maxAttempts) { attempt ->
        val (status, value) = read(attempt)
        val decided = classifyBoundaryRead(status, value, target)
        if (decided != null) return decided
    }
    return null
}

/** One bounded retry budget per sample per bracket, including exhausted probes. */
internal class BoundaryProbeMemo<Key>(private val target: Int) {
    private val decisions = HashMap<Key, BoundaryRead?>()

    suspend fun probe(
        key: Key,
        read: suspend (attempt: Int) -> Pair<DigitRecognitionStatus, Int?>
    ): BoundaryRead? {
        if (decisions.containsKey(key)) return decisions[key]
        val decision = resolveBoundaryRead(target = target, read = read)
        decisions[key] = decision
        return decision
    }
}

/** Null keeps the bracket unresolved. A real read narrows the same way as the existing loop. */
internal fun applyBoundaryProbe(low: Int, high: Int, middle: Int, read: BoundaryRead?): Pair<Int, Int>? {
    require(middle in low..high)
    if (read == null) return null
    return if (read == BoundaryRead.Target) low to middle else (middle + 1) to high
}

internal suspend fun findFirstPersistentBoundary(
    searchStart: Int,
    searchEnd: Int,
    sourceLastIndex: Int,
    groupNegativeProbes: Boolean = false,
    beforeProbe: suspend (index: Int, range: IntRange) -> Unit = { _, _ -> },
    inconclusive: MutableSet<Int> = HashSet(),
    confirmBracketEndpoint: suspend (Int) -> Boolean = { true },
    probeAt: suspend (Int) -> BoundaryRead?
): Int? {
    if (searchStart > searchEnd) return null
    val range = searchStart..searchEnd
    suspend fun probe(index: Int): BoundaryRead? {
        beforeProbe(index, range)
        val value = probeAt(index)
        if (value == null) inconclusive += index
        return value
    }

    var nextIndex = searchStart
    while (nextIndex <= searchEnd) {
        val index = nextIndex++
        if (groupNegativeProbes && index + 2 <= searchEnd) {
            val right = probe(index + 1)
            if (right == BoundaryRead.NotTarget && probe(index + 2) == BoundaryRead.NotTarget) {
                nextIndex = index + 3
                continue
            }
        }
        if (probe(index) != BoundaryRead.Target) continue
        if (index == sourceLastIndex && confirmBracketEndpoint(index)) return index
        val confirmationEnd = minOf(searchEnd, index + 2)
        for (next in (index + 1)..confirmationEnd) {
            if (probe(next) == BoundaryRead.Target) return index
        }
    }
    return null
}

internal suspend fun acceptConfirmation(
    ranges: List<IntRange>,
    sourceLastIndex: Int,
    groupNegativeProbes: Boolean,
    beforeProbe: suspend (index: Int, range: IntRange) -> Unit = { _, _ -> },
    confirmBracketEndpoint: suspend (Int) -> Boolean = { true },
    probe: suspend (Int) -> BoundaryRead?
): Int? {
    val inconclusive = HashSet<Int>()
    for (range in ranges) {
        val found = findFirstPersistentBoundary(
            searchStart = range.first,
            searchEnd = range.last,
            sourceLastIndex = sourceLastIndex,
            groupNegativeProbes = groupNegativeProbes,
            beforeProbe = beforeProbe,
            inconclusive = inconclusive,
            confirmBracketEndpoint = confirmBracketEndpoint,
            probeAt = probe
        ) ?: continue
        if (inconclusive.any { it < found }) return null
        return found
    }
    return null
}

internal suspend fun locateRefinedBoundary(
    sampleCount: Int,
    sourceLastIndex: Int,
    groupNegativeProbes: Boolean,
    binaryShouldContinue: (low: Int, high: Int) -> Boolean,
    confirmationRanges: (low: Int, lastIndex: Int) -> List<IntRange>,
    probe: suspend (index: Int) -> BoundaryRead?,
    beforeBinaryRead: suspend (middle: Int, low: Int, high: Int, coarse: Boolean) -> Unit = { _, _, _, _ -> },
    betweenPasses: suspend (low: Int, high: Int) -> Unit = { _, _ -> },
    beforeConfirmationProbe: suspend (index: Int, range: IntRange) -> Unit = { _, _ -> },
    confirmBracketEndpoint: suspend (Int) -> Boolean = { true }
): Int? {
    require(sampleCount > 0 && sourceLastIndex == sampleCount - 1)
    var low = 0
    var high = sampleCount - 1
    while (binaryShouldContinue(low, high)) {
        val middle = low + (high - low) / 2
        beforeBinaryRead(middle, low, high, true)
        val narrowed = applyBoundaryProbe(low, high, middle, probe(middle)) ?: return null
        low = narrowed.first
        high = narrowed.second
    }
    betweenPasses(low, high)
    while (low < high) {
        val middle = low + (high - low) / 2
        beforeBinaryRead(middle, low, high, false)
        val narrowed = applyBoundaryProbe(low, high, middle, probe(middle)) ?: return null
        low = narrowed.first
        high = narrowed.second
    }
    return acceptConfirmation(
        ranges = confirmationRanges(low, sourceLastIndex),
        sourceLastIndex = sourceLastIndex,
        groupNegativeProbes = groupNegativeProbes,
        beforeProbe = beforeConfirmationProbe,
        confirmBracketEndpoint = confirmBracketEndpoint,
        probe = probe
    )
}

internal suspend fun confirmsBracketEndpoint(
    endpointMs: Long,
    evidence: BracketEndpointEvidence?,
    read: suspend (Long) -> BoundaryRead?
): Boolean {
    // Until two distinct exact reads disprove persistence, keep the published
    // endpoint behavior for unknown, unsupported, sparse, and true EOF cases.
    if (evidence == null || evidence.provenSourceEnd) return true
    val following = evidence.nextPtsMs.asSequence().filter { it > endpointMs }.distinct().take(2).toList()
    if (following.size < 2 || following[0] >= following[1]) return true
    for (pts in following) {
        if (read(pts) != BoundaryRead.NotTarget) return true
    }
    return false
}
