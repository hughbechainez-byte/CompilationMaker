package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurboPreFallbackRefinementTest {
    @Test fun onlySkipsPreliminaryWorkWhenTurboCoarseResultAlreadyRequiresFullFallback() {
        assertTrue(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.FAST_TURBO_45, nonSequential = true))
        assertFalse(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.FAST_TURBO_45, nonSequential = false))
        assertFalse(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.FAST, nonSequential = true))
        assertFalse(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.HYPER_15, nonSequential = true))
        assertTrue(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.HYPER_10, nonSequential = true))
        assertFalse(shouldSkipTurboPreFallbackRefinement(profile = ScanProfile.HYPER_10, nonSequential = false))
    }
}
