package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurboPreFallbackRefinementTest {
    private val turboProfiles = setOf(ScanProfile.FAST_TURBO_45, ScanProfile.HYPER_15, ScanProfile.HYPER_10)

    private fun skips(profile: ScanProfile, vararg values: Int?): Boolean {
        val coarse = values.mapIndexed { i, value -> StatePoint(i * profile.checkpointIntervalMs, value) }
        val brackets = buildTransitionBrackets(despikeStatePoints(coarse))
        return shouldSkipTurboPreFallbackRefinement(
            profile,
            nonSequential = brackets.any { bracket ->
                bracket.fromNumber?.let { from -> bracket.toNumber != from + 1 } == true
            },
            tooFewReadable = hasTooFewReadableCheckpoints(coarse),
            hasBrackets = brackets.isNotEmpty()
        )
    }

    @Test fun skipsNonSequentialJumpsAndReversalsInEachTurboProfile() {
        for (profile in turboProfiles) {
            assertTrue(skips(profile, 1, 1, 3, 3))
            assertTrue(skips(profile, 4, 4, 2, 2))
            assertFalse(skips(profile, 1, 1, 2, 2))
        }
    }

    @Test fun usesStrictlyLessThanHalfOfRawCheckpoints() {
        for (profile in turboProfiles) {
            assertTrue(skips(profile, null, null, null, 1, 2))
            assertTrue(skips(profile, null, null, null, 1, 1, null, 1)) // Despiking raises 3/7 to 4/7.
            assertFalse(skips(profile, null, null, 1, 2))
            assertFalse(skips(profile, null, null, 1, 1, 2))
        }
    }

    @Test fun noBracketsMeansNoWorkToShortCircuit() {
        for (profile in turboProfiles) {
            assertFalse(skips(profile))
            assertFalse(skips(profile, null, null, null))
            assertFalse(skips(profile, null, 1, null))
        }
    }

    @Test fun fastAndOtherNonTurboProfilesStillRefine() {
        for (profile in ScanProfile.values().filterNot { it in turboProfiles }) {
            assertFalse(skips(profile, 1, 1, 3, 3))
            assertFalse(skips(profile, null, null, null, 1, 2))
        }
    }
}
