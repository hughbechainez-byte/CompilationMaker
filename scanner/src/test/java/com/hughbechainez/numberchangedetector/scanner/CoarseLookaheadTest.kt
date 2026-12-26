package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoarseLookaheadTest {
    private class Roi(val timeMs: Long) : AutoCloseable {
        var closes = 0
        override fun close() { closes++ }
    }

    @Test fun onlySingleLaneIndexedFastIsEligible() {
        assertTrue(isSingleLaneIndexedFast(ScanProfile.FAST, true, 1))
        assertFalse(isSingleLaneIndexedFast(ScanProfile.FAST, false, 1))
        assertFalse(isSingleLaneIndexedFast(ScanProfile.FAST, true, 2))
        for (profile in ScanProfile.values().filterNot { it == ScanProfile.FAST }) {
            assertFalse(isSingleLaneIndexedFast(profile, true, 1))
        }
    }

    @Test fun consumesEachAssignedFrameOnceIncludingMissingReads() = runBlocking {
        val requests = mutableListOf<Long>()
        val ahead = CoarseLookahead(this) { time ->
            requests += time
            if (time == 120_000L) null else Roi(time)
        }
        val first = requireNotNull(ahead.read(60_000L))
        ahead.start(120_000L)
        assertTrue(runCatching { ahead.start(180_000L) }.exceptionOrNull() is IllegalStateException)
        first.close()
        assertNull(ahead.read(120_000L))
        val last = requireNotNull(ahead.read(180_000L))
        ahead.discard()
        assertEquals(180_000L, last.timeMs)
        assertEquals(0, last.closes)
        last.close()
        assertEquals(listOf(60_000L, 120_000L, 180_000L), requests)
    }

    @Test fun abandonedReadClosesExactlyOnceAndNeverHandsOutTheWrongTime() = runBlocking {
        val roi = Roi(90_000L)
        val decoded = CompletableDeferred<Unit>()
        val ahead = CoarseLookahead(this) { decoded.complete(Unit); roi }
        ahead.start(roi.timeMs)
        decoded.await()
        assertTrue(runCatching { ahead.read(30_000L) }.exceptionOrNull() is IllegalStateException)
        ahead.discard()
        ahead.discard()
        assertEquals(1, roi.closes)
    }

    @Test fun decoderReleasesAnUndeliverableResultOnCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val late = Roi(120_000L)
        val lane = launch {
            readFrameOnIo {
                withContext(NonCancellable) {
                    started.complete(Unit)
                    complete.await()
                    late
                }
            }
            error("A cancelled lane must not consume a frame")
        }
        started.await()
        lane.cancel()
        complete.complete(Unit)
        lane.join()
        assertEquals(1, late.closes)

        val delivered = Roi(150_000L)
        assertEquals(delivered, readFrameOnIo { delivered })
        assertEquals(0, delivered.closes)
        delivered.close()
    }

    @Test fun cancellationWaitsForNativeReadAndReleasesLateRoi() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val late = Roi(90_000L)
        val lane = launch {
            val ahead = CoarseLookahead(this) {
                withContext(NonCancellable) {
                    started.complete(Unit)
                    complete.await()
                    late
                }
            }
            try {
                ahead.start(late.timeMs)
                awaitCancellation()
            } finally {
                ahead.discard()
            }
        }
        started.await()
        lane.cancel()
        complete.complete(Unit)
        lane.cancelAndJoin()
        assertTrue(lane.isCancelled)
        assertEquals(1, late.closes)
    }
}
