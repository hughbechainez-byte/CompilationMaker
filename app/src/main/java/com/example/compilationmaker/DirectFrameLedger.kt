package com.example.compilationmaker

import java.util.ArrayDeque

/** Decoder callbacks and encoder drains run on different threads. Never lock across a codec call. */
internal class DirectFrameLedger(segments: List<SegmentWindow>) {
    private val durationsUs = segments.map { Math.multiplyExact(it.endMs - it.startMs, 1_000L) }
    private val pending = ArrayDeque<Long>()
    private var clip = -1
    private var startUs = 0L
    private var lastUs = -1L
    private var count = 0
    private var ended = false

    @Synchronized fun begin(offsetUs: Long): Int {
        check(!ended && clip + 1 < durationsUs.size)
        if (clip >= 0) {
            check(lastUs >= startUs) { "Empty input clip" }
            startUs = Math.addExact(startUs, durationsUs[clip])
        }
        check(startUs == offsetUs) { "Unexpected composition offset" }
        return ++clip
    }

    // Backpressure only. The encoder may legitimately retain several frames before draining.
    @Synchronized fun hasCapacity() = !ended && pending.size < MAX_IN_FLIGHT

    @Synchronized fun submit(index: Int, localUs: Long): Long {
        check(index >= 0 && index == clip && hasCapacity())
        check(localUs in 0 until durationsUs[clip]) { "Frame outside source cut" }
        val ptsUs = Math.addExact(startUs, localUs)
        check(ptsUs > lastUs) { "Out-of-order input frame" }
        lastUs = ptsUs
        pending.addLast(ptsUs)
        count++
        return ptsUs
    }

    @Synchronized fun encoded(ptsUs: Long) {
        check(pending.pollFirst() == ptsUs) { "Encoder changed frame order or timestamps" }
    }

    @Synchronized fun end() {
        check(!ended && clip >= 0 && clip == durationsUs.lastIndex && lastUs >= startUs)
        ended = true
    }

    @Synchronized fun verify(muxedFrames: Int) {
        check(ended && pending.isEmpty() && count > 0 && muxedFrames == count) {
            "Incomplete direct video export"
        }
    }

    private companion object { const val MAX_IN_FLIGHT = 16 }
}
