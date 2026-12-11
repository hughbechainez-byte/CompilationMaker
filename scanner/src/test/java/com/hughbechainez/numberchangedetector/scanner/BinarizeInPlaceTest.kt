package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class BinarizeInPlaceTest {
    @Test
    fun paintsAroundAverageLumaAndDoesNotReuseOldThresholdState() {
        val pixels = intArrayOf(gray(0), gray(50), gray(100), gray(150))
        val luma = IntArray(pixels.size)
        binarizeInPlace(pixels, luma)
        assertArrayEquals(intArrayOf(0xff000000.toInt(), 0xff000000.toInt(), 0xffffffff.toInt(), 0xffffffff.toInt()), pixels)

        val next = intArrayOf(gray(20), gray(30), gray(40))
        val nextLuma = IntArray(next.size)
        binarizeInPlace(next, nextLuma)
        assertArrayEquals(intArrayOf(0xff000000.toInt(), 0xffffffff.toInt(), 0xffffffff.toInt()), next)
        assertArrayEquals(intArrayOf(20, 30, 40), nextLuma)
    }

    private fun gray(value: Int): Int =
        (0xff shl 24) or (value shl 16) or (value shl 8) or value
}
