package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectFrameLedgerTest {
    private val frames = DirectFrameLedger(listOf(SegmentWindow(20, 60), SegmentWindow(95, 170)))

    @Test fun allowsEncoderLagAcrossClipsAndKeepsPresentationGaps() {
        val first = frames.begin(0)
        assertEquals(0L, frames.submit(first, 0))
        assertEquals(39_000L, frames.submit(first, 39_000))
        val second = frames.begin(40_000)
        assertEquals(42_000L, frames.submit(second, 2_000))
        frames.encoded(0)
        frames.encoded(39_000)
        frames.end()
        assertThrows(IllegalStateException::class.java) { frames.verify(3) }
        frames.encoded(42_000)
        assertThrows(IllegalStateException::class.java) { frames.verify(2) }
        frames.verify(3)
    }

    @Test fun rejectsEmptyClipsLateCallbacksAndOutOfRangeFrames() {
        val first = frames.begin(0)
        assertThrows(IllegalStateException::class.java) { frames.begin(40_000) }
        assertThrows(IllegalStateException::class.java) { frames.submit(first, -1) }
        assertThrows(IllegalStateException::class.java) { frames.submit(first, 40_000) }
        frames.submit(first, 1_000)
        assertThrows(IllegalStateException::class.java) { frames.submit(first, 1_000) }
        assertThrows(IllegalStateException::class.java) { frames.end() }
        frames.begin(40_000)
        assertThrows(IllegalStateException::class.java) { frames.submit(first, 2_000) }
        assertThrows(IllegalStateException::class.java) { frames.end() }
    }

    @Test fun boundsInflightFramesAndRequiresMatchingEncoderTimestamps() {
        val first = frames.begin(0)
        repeat(16) { frames.submit(first, it.toLong()) }
        assertFalse(frames.hasCapacity())
        frames.encoded(0)
        assertTrue(frames.hasCapacity())
        assertThrows(IllegalStateException::class.java) { frames.encoded(2) }
    }

    @Test fun rejectsOffsetDriftAndIncompleteExports() {
        frames.submit(frames.begin(0), 15)
        frames.encoded(15)
        assertThrows(IllegalStateException::class.java) { frames.verify(1) }
        assertThrows(IllegalStateException::class.java) { frames.begin(40_001) }
    }
}
