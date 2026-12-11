package com.example.compilationmaker

import com.hughbechainez.numberchangedetector.scanner.ScanProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexedRefinementEnabledTest {
    @Test
    fun forcesIndexedRefinementForFastAndHyperProfiles() {
        for (profile in listOf(
            ScanProfile.FAST,
            ScanProfile.FAST_REUSE,
            ScanProfile.FAST_TURBO_45,
            ScanProfile.HYPER_15,
            ScanProfile.HYPER_10
        )) {
            assertTrue("$profile must use indexed refinement", indexedRefinementEnabled(profile, false))
        }
    }

    @Test
    fun preservesRequestForOtherProfilesAndDoesNotForceThem() {
        assertFalse(indexedRefinementEnabled(ScanProfile.BALANCED, false))
        assertTrue(indexedRefinementEnabled(ScanProfile.BALANCED, true))
        assertFalse(indexedRefinementEnabled(ScanProfile.PRECISE, false))
    }
}
