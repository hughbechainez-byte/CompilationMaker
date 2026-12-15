package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurboPreFallbackRefinementTest {
    @Test fun onlySkipsPreliminaryWorkWhenTurboCoarseResultAlreadyRequiresFullFallback() {
        assertTrue(shouldSkipTurboPreFallbackRefinement(turboCheckpointProfile = true, nonSequential = true))
        assertFalse(shouldSkipTurboPreFallbackRefinement(turboCheckpointProfile = true, nonSequential = false))
        assertFalse(shouldSkipTurboPreFallbackRefinement(turboCheckpointProfile = false, nonSequential = true))
        assertFalse(shouldSkipTurboPreFallbackRefinement(turboCheckpointProfile = false, nonSequential = false))
    }
}
