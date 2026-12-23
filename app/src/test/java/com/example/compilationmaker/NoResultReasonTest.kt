package com.example.compilationmaker

import com.hughbechainez.numberchangedetector.scanner.DigitEvidence
import com.hughbechainez.numberchangedetector.scanner.DigitRecognitionStatus.*
import com.hughbechainez.numberchangedetector.scanner.DigitRecognitionStatus
import com.hughbechainez.numberchangedetector.scanner.StatePoint
import org.junit.Assert.assertEquals
import org.junit.Test

class NoResultReasonTest {
    @Test fun readErrorsRemainRetryableWhileBlankAndStableScansRemainNoMatches() {
        for (reason in NoResultReason.values()) {
            val result = decidePipelineTerminalOutcome(0, 0, null, noResultReason = reason)
            val expected = if (reason == NoResultReason.READ_ERRORS) PipelineTerminalKind.FAILURE
                else PipelineTerminalKind.NO_RESULTS
            assertEquals(expected, result.kind)
        }
    }

    private fun checkpoint(status: DigitRecognitionStatus) =
        StatePoint(0, 6, DigitEvidence(0, null, if (status == PARSED) 6 else null, "", 1f, "test", status, 1))

    @Test fun allUnreadableFramesRecommendCheckingTheAreaEvenAfterGapFilling() {
        val points = List(40) { checkpoint(NO_TEXT) } + List(2) { checkpoint(NO_VALID_INTEGER) }
        assertEquals(NoResultReason.UNREADABLE_COUNTER, noResultReason(points, 0))
    }

    @Test fun lostFramesAndTimeoutsAreNotEvidenceOfAnEmptyArea() {
        for (status in listOf(TIMEOUT, INVALID_FRAME, OCR_FAILURE)) {
            assertEquals(NoResultReason.READ_ERRORS, noResultReason(listOf(checkpoint(status), checkpoint(NO_TEXT)), 0))
        }
        assertEquals(NoResultReason.READ_ERRORS, noResultReason(emptyList(), 0))
    }

    @Test fun aStableCounterAndAnUnconfirmedJumpHaveSeparateOutcomes() {
        val points = listOf(checkpoint(PARSED), checkpoint(PARSED))
        assertEquals(NoResultReason.NO_CHANGE, noResultReason(points, 0))
        assertEquals(NoResultReason.UNCONFIRMED, noResultReason(points, 1))
    }
}
