package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class BoundaryProbeTest {
    private val twoFps = listOf(75_000L, 75_500L, 76_000L, 76_500L, 77_000L, 77_500L)

    @Test
    fun recoveredTimeoutBecomesTheTarget() = runBlocking {
        val calls = mutableListOf<Int>()
        val decision = resolveBoundaryRead(target = 2) { attempt ->
            calls += attempt
            if (attempt == 0) DigitRecognitionStatus.TIMEOUT to null
            else DigitRecognitionStatus.PARSED to 2
        }
        assertEquals(BoundaryRead.Target, decision)
        assertEquals(listOf(0, 1), calls)
    }

    @Test
    fun persistentTimeoutStaysUncertain() = runBlocking {
        val calls = mutableListOf<Int>()
        val decision = resolveBoundaryRead(target = 2) { attempt ->
            calls += attempt
            DigitRecognitionStatus.OCR_FAILURE to null
        }
        assertNull(decision)
        assertEquals(listOf(0, 1), calls)
    }

    @Test
    fun ordinaryNegativeEvidenceIsNotRetried() = runBlocking {
        val calls = mutableListOf<Int>()
        val noText = resolveBoundaryRead(target = 2) { attempt ->
            calls += attempt
            DigitRecognitionStatus.NO_TEXT to null
        }
        val otherNumber = resolveBoundaryRead(target = 2) {
            DigitRecognitionStatus.PARSED to 1
        }
        assertEquals(BoundaryRead.NotTarget, noText)
        assertEquals(BoundaryRead.NotTarget, otherNumber)
        assertEquals(listOf(0), calls)
    }

    @Test
    fun timeoutThenNoTextIsAGenuineNegative() = runBlocking {
        val decision = resolveBoundaryRead(target = 2) { attempt ->
            if (attempt == 0) DigitRecognitionStatus.TIMEOUT to null
            else DigitRecognitionStatus.NO_TEXT to null
        }
        assertEquals(BoundaryRead.NotTarget, decision)
    }

    @Test
    fun invalidFrameStaysDecisiveAndFailuresAreNotCached() {
        assertEquals(
            BoundaryRead.NotTarget,
            classifyBoundaryRead(DigitRecognitionStatus.INVALID_FRAME, null, 2)
        )
        assertEquals(
            BoundaryRead.NotTarget,
            classifyBoundaryRead(DigitRecognitionStatus.NO_VALID_INTEGER, null, 2)
        )
        assertNull(classifyBoundaryRead(DigitRecognitionStatus.TIMEOUT, 2, 2))
        assertNull(classifyBoundaryRead(DigitRecognitionStatus.OCR_FAILURE, null, 2))
        assertEquals(false, exactProbeCacheable(DigitRecognitionStatus.TIMEOUT))
        assertEquals(false, exactProbeCacheable(DigitRecognitionStatus.OCR_FAILURE))
        assertEquals(true, exactProbeCacheable(DigitRecognitionStatus.PARSED))
        assertEquals(true, exactProbeCacheable(DigitRecognitionStatus.NO_TEXT))
        assertEquals(true, exactProbeCacheable(DigitRecognitionStatus.NO_VALID_INTEGER))
        assertEquals(true, exactProbeCacheable(DigitRecognitionStatus.INVALID_FRAME))
    }

    @Test
    fun inconclusiveProbeDoesNotMoveLow() {
        assertNull(applyBoundaryProbe(0, 4, 2, null))
        assertEquals(0 to 2, applyBoundaryProbe(0, 4, 2, BoundaryRead.Target))
        assertEquals(3 to 4, applyBoundaryProbe(0, 4, 2, BoundaryRead.NotTarget))
    }

    @Test
    fun cancellationDuringRetryPropagates() = runBlocking {
        var attempts = 0
        try {
            resolveBoundaryRead(target = 2) { attempt ->
                attempts++
                if (attempt == 0) DigitRecognitionStatus.TIMEOUT to null
                else throw CancellationException("stop")
            }
            fail("cancellation should propagate")
        } catch (cancelled: CancellationException) {
            assertEquals(2, attempts)
            assertEquals("stop", cancelled.message)
        }
    }

    @Test
    fun decisiveProbesMatchTheExistingPersistentSearch() = runBlocking {
        for (mask in 0 until 512) {
            val value: suspend (Int) -> Int? = { if (mask and (1 shl it) != 0) 7 else null }
            val probe: suspend (Int) -> BoundaryRead? = {
                if (mask and (1 shl it) != 0) BoundaryRead.Target else BoundaryRead.NotTarget
            }
            for (start in 0..8) for (end in start..8) {
                assertEquals(
                    findFirstPersistentTargetIndex(start, end, 8, 7, groupNegativeProbes = false, valueAt = value),
                    findFirstPersistentBoundary(start, end, 8, groupNegativeProbes = false,
                        confirmBracketEndpoint = { it == 8 }, probeAt = probe)
                )
                assertEquals(
                    findFirstPersistentTargetIndex(start, end, 8, 7, groupNegativeProbes = true, valueAt = value),
                    findFirstPersistentBoundary(start, end, 8, groupNegativeProbes = true,
                        confirmBracketEndpoint = { it == 8 }, probeAt = probe)
                )
            }
        }
    }

    @Test
    fun secondWindowKeepsAnEarlierInconclusiveProbe() = runBlocking {
        val reads = listOf(
            BoundaryRead.NotTarget,
            null,
            BoundaryRead.Target,
            BoundaryRead.Target
        )
        val found = acceptConfirmation(
            ranges = listOf(1..1, 2..3),
            sourceLastIndex = 3,
            groupNegativeProbes = false,
            probe = { reads[it] }
        )
        assertNull(found)
    }

    @Test
    fun laterInconclusiveNeighborDoesNotRejectAnEarlierTarget() = runBlocking {
        val reads = listOf(BoundaryRead.Target, null, BoundaryRead.Target)
        val found = acceptConfirmation(
            ranges = listOf(0..2),
            sourceLastIndex = 2,
            groupNegativeProbes = false,
            probe = { reads[it] }
        )
        assertEquals(0, found)
    }

    @Test
    fun recoveredSamePtsTimeoutConfirms75000() = runBlocking {
        val calls = IntArray(twoFps.size)
        val index = locateScripted(twoFps, calls, listOf(
            listOf(DigitRecognitionStatus.TIMEOUT to null, DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2)
        ))
        assertEquals(0, index)
        assertEquals(75_000L, twoFps[checkNotNull(index)])
        assertEquals(2, calls[0])
    }

    @Test
    fun persistentTimeoutDoesNotClaim76500() = runBlocking {
        val calls = IntArray(twoFps.size)
        val failure = listOf(DigitRecognitionStatus.OCR_FAILURE to null, DigitRecognitionStatus.OCR_FAILURE to null)
        val index = locateScripted(twoFps, calls, listOf(
            failure,
            failure,
            failure,
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2)
        ))
        assertNull(index)
        assertEquals(2, calls[2])
        assertEquals(0, calls[3])
    }

    @Test
    fun genuineNoTextStillClaims76500() = runBlocking {
        val calls = IntArray(twoFps.size)
        val negative = listOf(DigitRecognitionStatus.NO_TEXT to null)
        val index = locateScripted(twoFps, calls, listOf(
            negative,
            negative,
            negative,
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2)
        ))
        assertEquals(3, index)
        assertEquals(76_500L, twoFps[checkNotNull(index)])
        assertEquals(1, calls[2])
        assertEquals(0, calls[0])
    }

    @Test
    fun timeoutThatResolvesToNoTextStillClaims76500() = runBlocking {
        val calls = IntArray(twoFps.size)
        val negative = listOf(DigitRecognitionStatus.NO_TEXT to null)
        val index = locateScripted(twoFps, calls, listOf(
            negative,
            negative,
            listOf(DigitRecognitionStatus.TIMEOUT to null, DigitRecognitionStatus.NO_TEXT to null),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2),
            listOf(DigitRecognitionStatus.PARSED to 2)
        ))
        assertEquals(3, index)
        assertEquals(2, calls[2])
    }

    @Test
    fun laterTimeoutLeavesTheEarlierPersistentTarget() = runBlocking {
        val times = (0..15).map { it * 33L }
        val reads = Array<BoundaryRead?>(times.size) { index ->
            when {
                index < 5 -> BoundaryRead.NotTarget
                index == 6 -> null
                else -> BoundaryRead.Target
            }
        }
        val index = locateRefinedBoundary(
            sampleCount = times.size,
            sourceLastIndex = times.lastIndex,
            groupNegativeProbes = false,
            binaryShouldContinue = { low, high -> refinementBinaryShouldContinue(low, high, times) },
            confirmationRanges = ::persistentConfirmationRanges,
            probe = { reads[it] }
        )
        assertEquals(5, index)
    }

    @Test
    fun locatePropagatesCancellation() = runBlocking {
        try {
            locateRefinedBoundary(
                sampleCount = 4,
                sourceLastIndex = 3,
                groupNegativeProbes = false,
                binaryShouldContinue = { _, _ -> false },
                confirmationRanges = { low, last -> listOf(low..last) },
                probe = { throw CancellationException("stop") }
            )
            fail("cancellation should propagate")
        } catch (cancelled: CancellationException) {
            assertEquals("stop", cancelled.message)
        }
    }

    @Test
    fun exhaustedProbeDoesNotSpendAnotherRetryBudget() = runBlocking {
        val memo = BoundaryProbeMemo<Int>(target = 2)
        var calls = 0
        repeat(2) {
            assertNull(memo.probe(7) {
                calls++
                DigitRecognitionStatus.TIMEOUT to null
            })
        }
        assertEquals(2, calls)
    }

    private suspend fun locateScripted(
        times: List<Long>,
        calls: IntArray,
        scripts: List<List<Pair<DigitRecognitionStatus, Int?>>>
    ): Int? {
        val memo = BoundaryProbeMemo<Int>(target = 2)
        return locateRefinedBoundary(
            sampleCount = times.size,
            sourceLastIndex = times.lastIndex,
            groupNegativeProbes = false,
            binaryShouldContinue = { low, high -> refinementBinaryShouldContinue(low, high, times) },
            confirmationRanges = ::persistentConfirmationRanges,
            probe = { sample ->
                memo.probe(sample) { attempt ->
                    calls[sample]++
                    scripts[sample][attempt]
                }
            }
        )
    }
}
