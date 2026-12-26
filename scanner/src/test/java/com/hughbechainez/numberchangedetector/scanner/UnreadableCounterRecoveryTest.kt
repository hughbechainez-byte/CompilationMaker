package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnreadableCounterRecoveryTest {
    private fun read(time: Long, value: Int?) = DigitEvidence(
        time, time, value, value?.toString().orEmpty(), .86f, "raw",
        if (value == null) DigitRecognitionStatus.NO_TEXT else DigitRecognitionStatus.PARSED, 12L
    )

    private val blank = List(53) {
        val time = it * 30_000L
        StatePoint(time, null, read(time, null))
    }

    @Test fun probesAreBoundedAndReuseExistingGridTimes() {
        val times = unreadableProbeTimes(ScanProfile.FAST_REUSE, 320, 640, blank)
        assertEquals(listOf(0L, 300_000L, 600_000L, 930_000L, 1_230_000L, 1_560_000L), times)
        assertEquals(listOf(0L, 30_000L), unreadableProbeTimes(ScanProfile.FAST_REUSE, 320, 640, blank.take(2)))
        assertTrue(unreadableProbeTimes(ScanProfile.FAST_REUSE, 320, 640, blank.take(1)).isEmpty())
        assertTrue(unreadableProbeTimes(ScanProfile.FAST_REUSE, 320, 320, blank).isEmpty())
        ScanProfile.values().filterNot { it == ScanProfile.FAST_REUSE }.forEach {
            assertTrue(unreadableProbeTimes(it, 320, 640, blank).isEmpty())
        }
    }

    @Test fun rejectsReadErrorsMissingEvidenceAndEvenOneRealObservation() {
        fun probes(evidence: DigitEvidence?) = unreadableProbeTimes(
            ScanProfile.FAST_REUSE, 320, 640, listOf(StatePoint(0, null, evidence)) + blank.drop(1)
        )
        assertTrue(probes(null).isEmpty())
        assertTrue(probes(read(0, 4)).isEmpty())
        for (status in listOf(DigitRecognitionStatus.INVALID_FRAME, DigitRecognitionStatus.TIMEOUT,
            DigitRecognitionStatus.OCR_FAILURE)) {
            assertTrue(probes(read(0, null).copy(status = status)).isEmpty())
        }
        assertEquals(6, probes(read(0, null).copy(status = DigitRecognitionStatus.NO_VALID_INTEGER)).size)
    }

    @Test fun blankStaticUncertainAndSingleReadProbesNeverTriggerAFullPass() {
        val start = read(0, 1)
        val end = read(30_000, 2)
        assertTrue(supportsCounterRetry(listOf(start, end)))
        assertFalse(supportsCounterRetry(blank.take(6).map { it.evidence!! }))
        assertFalse(supportsCounterRetry(listOf(start)))
        assertFalse(supportsCounterRetry(listOf(start, read(30_000, 1))))
        assertFalse(supportsCounterRetry(listOf(start, end.copy(confidence = .74f))))
        assertFalse(supportsCounterRetry(listOf(start, end.copy(requestedTimeMs = 0))))
        assertFalse(supportsCounterRetry(listOf(start, read(30_000, 6))))
        assertFalse(supportsCounterRetry(listOf(start, read(30_000, 9).copy(topologyDecision = "AMBIGUOUS"))))
        assertTrue(supportsCounterRetry(listOf(start, read(30_000, 9).copy(topologyDecision = "NINE"))))
    }

    @Test fun requiresAllBracketsAndTwoDistinctStrongExactReadsPerCut() {
        val brackets = listOf(TransitionBracket(0, 30_000, null, 1), TransitionBracket(30_000, 60_000, 1, 2))
        val first = TransitionMark(10_000, 10_000, null, 1, .86f, evidence = listOf(read(10_000, 1), read(10_033, 1)))
        val change = TransitionMark(45_000, 45_000, 1, 2, .86f, evidence = listOf(read(45_000, 2), read(45_033, 2)))
        assertTrue(confirmedCounterRecovery(brackets, listOf(first, change)))
        assertFalse(confirmedCounterRecovery(brackets, listOf(first)))
        assertFalse(confirmedCounterRecovery(brackets.take(1), listOf(first)))
        for (weak in listOf(read(45_000, 2), read(45_033, 1), read(45_033, 2).copy(actualFramePtsMs = null),
            read(45_033, 2).copy(confidence = .6f))) {
            val incomplete = change.copy(evidence = listOf(read(45_000, 2), weak))
            assertFalse(confirmedCounterRecovery(brackets, listOf(first, incomplete)))
        }
    }
}
