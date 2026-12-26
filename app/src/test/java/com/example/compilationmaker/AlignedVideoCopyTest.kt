package com.example.compilationmaker

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlignedVideoCopyTest {
    private val tracks = AlignedVideoCopy.Tracks(582, 328, 48_000, 2)
    private val cuts = listOf(SegmentWindow(1000, 3000), SegmentWindow(6000, 9000))
    private fun packet(time: Long) = ByteBuffer.allocate(8).putLong(0, time)
    private val source = listOf(1L, 3L, 6L, 9L).associate { it * 1_000_000 to packet(it) }
    private val copied = mapOf(0L to packet(1), 2_000_000L to packet(6))

    @Test fun positiveFirstCutRequiresBothExactEdgesOfEveryClip() {
        val probe = AlignedVideoCopy.plan(cuts, tracks, source::get)
        assertEquals("exact_sync_edges", probe.reason)
        val plan = requireNotNull(probe.plan)
        assertEquals(5000L, plan.durationMs)
        assertEquals(copied, plan.joins)
        for (time in source.keys) {
            // A keyframe just one microsecond late must not round into this cut.
            val shifted = source.minus(time).plus(time + 1 to packet(time))
            val miss = AlignedVideoCopy.plan(cuts, tracks, shifted::get)
            assertNull(miss.plan)
            assertEquals(if (time == 1_000_000L || time == 6_000_000L) "start_not_exact_sync"
                else "end_not_exact_sync", miss.reason)
        }
    }

    @Test fun commonMisalignmentStopsAtFirstSeekAndZeroStartsStillCheckLaterClips() {
        val seeks = mutableListOf<Long>()
        assertNull(AlignedVideoCopy.plan(cuts, tracks) { seeks += it; null }.plan)
        assertEquals(listOf(1_000_000L), seeks)
        val zero = listOf(SegmentWindow(0, 3000), SegmentWindow(6050, 9000))
        val probe = AlignedVideoCopy.plan(zero, tracks, source.plus(0L to packet(0))::get)
        assertEquals("start_not_exact_sync", probe.reason)
    }

    @Test fun malformedAndOverlappingWindowsCannotAuthorizeCopy() {
        for (invalid in listOf(
            emptyList(), cuts.reversed(), listOf(SegmentWindow(-1, 3)),
            listOf(SegmentWindow(0, Long.MAX_VALUE)), listOf(SegmentWindow(3, 3)),
            listOf(SegmentWindow(1, 5), SegmentWindow(3, 7))
        )) assertNull(AlignedVideoCopy.plan(invalid, tracks, ::packet).plan)
    }

    @Test fun outputMustPreserveTrackPropertiesDurationAndPacketAtEveryJoin() {
        val plan = AlignedVideoCopy.plan(cuts, tracks, source::get).plan!!
        fun matches(
            output: AlignedVideoCopy.Tracks = tracks, duration: Long = 5000, video: String = "copy",
            audio: String = "transmuxed", packets: Map<Long, ByteBuffer> = copied
        ) = AlignedVideoCopy.matches(plan, output, duration, video, audio, packets::get)
        assertTrue(matches())
        assertFalse(matches(duration = 5051))
        assertFalse(matches(duration = 4949))
        assertFalse(matches(output = tracks.copy(rate = 44_100)))
        assertFalse(matches(output = tracks.copy(channels = 1)))
        assertFalse(matches(output = tracks.copy(height = 326)))
        assertFalse(matches(video = "transcoded"))
        assertFalse(matches(audio = "na"))
        assertFalse(matches(audio = "transcoded"))
        assertFalse(matches(packets = copied.minus(0L)))
        assertFalse(matches(packets = copied.plus(2_000_000L to packet(7))))
        assertFalse(matches(packets = copied.minus(2_000_000L).plus(2_000_001L to packet(6))))
    }

    @Test fun silentSourceMustRemainSilent() {
        val silent = tracks.copy(rate = null, channels = null)
        val plan = AlignedVideoCopy.plan(cuts, silent, source::get).plan!!
        assertTrue(AlignedVideoCopy.matches(plan, silent, 5000, "copy", "na", copied::get))
        assertFalse(AlignedVideoCopy.matches(plan, tracks, 5000, "copy", "transmuxed", copied::get))
    }
}
