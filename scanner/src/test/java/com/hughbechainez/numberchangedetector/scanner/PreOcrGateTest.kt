package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreOcrGateTest {
    @Test fun overlayShapeOwnsItsPackedPixelsAfterTheLaneReusesTheInputBuffer() {
        val cache = CoarseOverlayCache()
        val pixels = IntArray(64) { if (it < 16) 0xffffff else 0 }
        val shape = requireNotNull(cache.shape(8, 8, pixels))
        pixels.fill(0)
        assertEquals(CoarseOverlayCache.Shape(8, 8, ByteArray(16) { if (it < 4) 0xaa.toByte() else 0 }), shape)
        assertEquals(null, cache.shape(8, 8, pixels))
        assertEquals(null, cache.shape(8, 8, IntArray(63)))
    }

    @Test
    fun identicalAndSubFourMeanDeltasSkipButFourDoesNot() {
        val previous = IntArray(256) { 100 }
        assertTrue(preOcrShouldSkip(previous, previous.copyOf(), exactPresentationTime = false))
        assertTrue(preOcrShouldSkip(previous, IntArray(256) { 103 }, exactPresentationTime = false))
        assertFalse(preOcrShouldSkip(previous, IntArray(256) { 104 }, exactPresentationTime = false))
        assertFalse(preOcrShouldSkip(previous, previous, exactPresentationTime = true))
        assertFalse(preOcrShouldSkip(null, previous, exactPresentationTime = false))
    }

    @Test
    fun integerMeanUsesExactSumThresholdsAndSixteenBySixteenSamplesSourceStride() {
        val zeros = IntArray(256)
        val sum1023 = IntArray(256).also {
            for (index in 0 until 255) it[index] = 4
            it[255] = 3
        }
        val sum1024 = IntArray(256) { 4 }
        assertTrue(preOcrShouldSkip(zeros, sum1023, exactPresentationTime = false))
        assertFalse(preOcrShouldSkip(zeros, sum1024, exactPresentationTime = false))
        assertEquals(3, meanAbsLumaDelta(zeros, sum1023))
        assertEquals(4, meanAbsLumaDelta(zeros, sum1024))

        val pixels = IntArray(32 * 32) { index ->
            val gray = index % 256
            (0xff shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        val thumb = coarseLumaThumb(pixels, width = 32, height = 32)
        assertEquals(256, thumb.size)
        for (y in 0 until 16) for (x in 0 until 16) {
            val sy = y * 32 / 16
            val sx = x * 32 / 16
            assertEquals(pixels[sy * 32 + sx] and 0xff, thumb[y * 16 + x])
        }
    }

    @Test
    fun flatAggressiveMissUsesMeanAbsoluteDeviationStrictlyBelowThree() {
        assertTrue(shouldSkipAggressiveBinarize(IntArray(256) { 100 }))
        assertTrue(shouldSkipAggressiveBinarize(IntArray(256) { if (it == 0) 102 else 100 }))
        assertFalse(shouldSkipAggressiveBinarize(IntArray(256) { if (it % 2 == 0) 80 else 120 }))
        assertEquals(0, meanAbsLumaDeviation(IntArray(256) { 100 }))
    }
}
