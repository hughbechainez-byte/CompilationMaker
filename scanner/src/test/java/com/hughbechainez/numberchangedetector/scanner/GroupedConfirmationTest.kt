package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class GroupedConfirmationTest {
    @Test fun matchesOriginalOnEveryNineFrameTimelineIncludingTruncatedSearchEnds() = runBlocking {
        for (mask in 0 until 512) {
            val value: suspend (Int) -> Int? = { if (mask and (1 shl it) != 0) 7 else null }
            for (start in 0..8) for (end in start..8) {
                assertEquals(findFirstPersistentTargetIndex(start, end, 8, 7, valueAt = value),
                    findFirstPersistentTargetIndex(start, end, 8, 7, true, value))
            }
        }
    }
}
