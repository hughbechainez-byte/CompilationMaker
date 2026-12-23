package com.hughbechainez.numberchangedetector.scanner

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.floor

class RoiRotationTest {
    @Test fun onlySingleDigitSequentialTransitionsMayUseFilteredRefinement() {
        assertTrue(TransitionBracket(0, 30_000, 8, 9).supportsFilteredRefinement())
        assertFalse(TransitionBracket(0, 30_000, 9, 10).supportsFilteredRefinement())
        assertFalse(TransitionBracket(0, 30_000, 10, 11).supportsFilteredRefinement())
        assertFalse(TransitionBracket(0, 30_000, null, 1).supportsFilteredRefinement())
        assertFalse(TransitionBracket(0, 30_000, 3, 5).supportsFilteredRefinement())
    }

    @Test fun nativeFilterCropKeepsTheScaledGridAndBoundsAllocation() {
        val plan = requireNotNull(CodecFramePlanner.plan(
            CodecCrop(0, 0, 1280, 720), 320, 0, ScanWindow(0f, .8f, .1f, .2f)
        ))
        val native = requireNotNull(plan.nativeRoiForFiltering())
        assertEquals(128, native.outputWidth)
        assertEquals(144, native.outputHeight)
        assertEquals(plan.top * 4, native.top)
        assertEquals(plan.bottom * 4, native.bottom)
        assertNull(plan.copy(uprightWidth = 1281).nativeRoiForFiltering())
        assertNull(plan.copy(uprightHeight = 721).nativeRoiForFiltering())
        assertNull(plan.copy(top = 0, right = 320).nativeRoiForFiltering())
    }

    @Test fun sparseBracketsRequireDistinctWholePresentationTimesEvenWithReordering() {
        assertTrue(sparseCodecBracket(listOf(0L, 1500L, 500L, 1000L), true))
        assertFalse(sparseCodecBracket(listOf(0L, 500L, 1000L), false))
        assertFalse(sparseCodecBracket(listOf(0L, 1000L, 500L, 500L), true))
        assertFalse(sparseCodecBracket(listOf(0L, 500L, 700L), true))
        assertFalse(sparseCodecBracket(listOf(0L, 500L), true))
    }

    @Test
    fun roiMatchesUprightScaledCropAndMapsCornerPixelsForEveryRotation() {
        val crop = CodecCrop(left = 0, top = 0, right = 1_280, bottom = 720)
        val roi = ScanWindow(0.72f, 0.70f, 0.28f, 0.30f)
        for (rotation in listOf(0, 90, 180, 270)) {
            val uprightWidth = if (rotation == 90 || rotation == 270) 720 else 1_280
            val uprightHeight = if (rotation == 90 || rotation == 270) 1_280 else 720
            val scaledWidth = 256
            val scaledHeight = maxOf(1, (uprightHeight.toFloat() * scaledWidth / uprightWidth).toInt())
            val left = floor(scaledWidth * roi.xFraction).toInt().coerceIn(0, scaledWidth - 1)
            val top = floor(scaledHeight * roi.yFraction).toInt().coerceIn(0, scaledHeight - 1)
            val right = ceil(scaledWidth * (roi.xFraction + roi.widthFraction)).toInt()
                .coerceIn(left + 1, scaledWidth)
            val bottom = ceil(scaledHeight * (roi.yFraction + roi.heightFraction)).toInt()
                .coerceIn(top + 1, scaledHeight)

            val plan = requireNotNull(CodecFramePlanner.plan(crop, 256, rotation, roi))
            assertEquals("rotation=$rotation output width", right - left, plan.outputWidth)
            assertEquals("rotation=$rotation output height", bottom - top, plan.outputHeight)

            for ((x, y) in listOf(0 to 0, plan.outputWidth - 1 to plan.outputHeight - 1)) {
                val uprightX = ((left + x).toLong() * uprightWidth / scaledWidth).toInt()
                val uprightY = ((top + y).toLong() * uprightHeight / scaledHeight).toInt()
                val expected = when (rotation) {
                    0 -> CodecPixel(uprightX, uprightY)
                    90 -> CodecPixel(uprightY, uprightWidth - 1 - uprightX)
                    180 -> CodecPixel(uprightWidth - 1 - uprightX, uprightHeight - 1 - uprightY)
                    else -> CodecPixel(uprightHeight - 1 - uprightY, uprightX)
                }
                assertEquals("rotation=$rotation pixel=($x,$y)", expected, plan.codedPixel(x, y))
            }
        }
    }
}

class PlaneOffsetTest {
    @Test
    fun cropOriginIsNotAddedTwiceForEitherPlanePixelStride() {
        val crop = CodecCrop(left = 8, top = 4, right = 24, bottom = 20)
        for (pixelStride in listOf(1, 2)) {
            val layout = CodecPlaneLayout(position = 11, rowStride = 32, pixelStride = pixelStride)
            val offset = CodecFramePlanner.planeOffset(layout, crop, sampleX = 11, sampleY = 7)
            val expected = 11 + 3 * 32 + 3 * pixelStride
            val incorrectDoubleCrop = 11 + 3 * 32 + (8 + 3) * pixelStride
            assertEquals(expected, offset)
            assertFalse("crop origin was double counted", offset == incorrectDoubleCrop)
        }
    }
}

class ForwardReuseTest {
    @Test
    fun sequentialReuseHonorsDecoderStateAndTwoPointFiveSecondLimit() {
        assertFalse(CodecFramePlanner.shouldForwardReuse(false, false, false, 101L, 100L))
        assertFalse(CodecFramePlanner.shouldForwardReuse(true, true, false, 101L, 100L))
        assertFalse(CodecFramePlanner.shouldForwardReuse(true, false, true, 101L, 100L))
        assertFalse(CodecFramePlanner.shouldForwardReuse(true, false, false, 100L, 100L))
        assertFalse(CodecFramePlanner.shouldForwardReuse(true, false, false, 99L, 100L))
        assertFalse(CodecFramePlanner.shouldForwardReuse(true, false, false, 2_500_101L, 100L))
        assertTrue(CodecFramePlanner.shouldForwardReuse(true, false, false, 101L, 100L))
        assertTrue(CodecFramePlanner.shouldForwardReuse(true, false, false, 2_500_100L, 100L))
    }
}

class ExactFrameRouteTest {
    @Test
    fun sparseOrFirstExactFramesUseRetrieverAndDenseFramesUseCodec() {
        assertFalse(useCodecForExactFrame(null, 0L))
        assertTrue(useCodecForExactFrame(0L, 200L))
        assertFalse(useCodecForExactFrame(0L, 201L))
        assertFalse(useCodecForExactFrame(1_000L, 500L))
    }
}

class PtsMatchTest {
    @Test
    fun exactPtsToleranceAcceptsOnlyWithinNineHundredNinetyNineMicroseconds() {
        val target = 1_000_000L
        assertTrue(CodecFramePlanner.ptsMatches(target - 999L, target))
        assertTrue(CodecFramePlanner.ptsMatches(target + 999L, target))
        assertTrue(CodecFramePlanner.ptsMatches(target, target))
        assertFalse(CodecFramePlanner.ptsMatches(target - 1_000L, target))
        assertFalse(CodecFramePlanner.ptsMatches(target + 1_000L, target))
        assertFalse(CodecFramePlanner.ptsMatches(target + 33_000L, target))
        assertTrue(CodecFramePlanner.ptsMatches(target, target, requireExact = true))
        assertFalse(CodecFramePlanner.ptsMatches(target - 1L, target, requireExact = true))
        assertFalse(CodecFramePlanner.ptsMatches(target + 1L, target, requireExact = true))
    }
}

class PixelIdentityTest {
    @Test
    fun rotatedCropsUseTheSamePixelsWithPaddingAndInterleavedChroma() {
        val crop = CodecCrop(6, 10, 143, 87)
        val layouts = listOf(
            CodecPlaneLayout(17, 160, 1),
            CodecPlaneLayout(7, 144, 2),
            CodecPlaneLayout(8, 144, 2)
        )
        fun byteAt(plane: Int, offset: Int) = (offset * 37 + plane * 73) and 255
        for (rotation in listOf(0, 90, 180, 270)) {
            val plan = requireNotNull(CodecFramePlanner.plan(crop, 97, rotation, ScanWindow(.21f, .17f, .42f, .63f)))
            val actual = requireNotNull(CodecFramePlanner.convertToArgb(plan, layouts, ::byteAt))
            val expected = IntArray(plan.outputWidth * plan.outputHeight) { index ->
                val pixel = plan.codedPixel(index % plan.outputWidth, index / plan.outputWidth)
                val x = pixel.x - crop.left
                val y = pixel.y - crop.top
                val chroma = (y / 2) * 144 + (x / 2) * 2
                legacyYuvToArgb(byteAt(0, 17 + y * 160 + x), byteAt(1, 7 + chroma), byteAt(2, 8 + chroma))
            }
            assertArrayEquals("rotation=$rotation", expected, actual)
        }
    }

    @Test
    fun zeroOriginUnrotatedConversionMatchesLegacyNestedLoopFormula() {
        val crop = CodecCrop(left = 0, top = 0, right = 4, bottom = 4)
        val plan = requireNotNull(
            CodecFramePlanner.plan(
                crop = crop,
                targetWidthPx = 64,
                rotationDegrees = 0,
                roi = ScanWindow(0f, 0f, 1f, 1f)
            )
        )
        val yPlane = byteArrayOf(
            16, 32, 48, 64,
            80, 96, 112, 128.toByte(),
            144.toByte(), 160.toByte(), 176.toByte(), 192.toByte(),
            208.toByte(), 224.toByte(), 240.toByte(), 255.toByte()
        )
        val uPlane = byteArrayOf(90, 110, 130.toByte(), 150.toByte())
        val vPlane = byteArrayOf(170.toByte(), 150.toByte(), 130.toByte(), 110)
        val planes = listOf(yPlane, uPlane, vPlane)
        val layouts = listOf(
            CodecPlaneLayout(position = 0, rowStride = 4, pixelStride = 1),
            CodecPlaneLayout(position = 0, rowStride = 2, pixelStride = 1),
            CodecPlaneLayout(position = 0, rowStride = 2, pixelStride = 1)
        )
        val actual = requireNotNull(
            CodecFramePlanner.convertToArgb(plan, layouts) { planeIndex, offset ->
                planes[planeIndex][offset].toInt() and 0xff
            }
        )

        val expected = IntArray(plan.outputWidth * plan.outputHeight)
        for (y in 0 until plan.outputHeight) {
            for (x in 0 until plan.outputWidth) {
                val sx = crop.left + x * crop.width / plan.outputWidth
                val sy = crop.top + y * crop.height / plan.outputHeight
                fun sample(planeIndex: Int, sampleX: Int, sampleY: Int): Int {
                    val layout = layouts[planeIndex]
                    val offset = layout.position + sampleY * layout.rowStride + sampleX * layout.pixelStride
                    return planes[planeIndex][offset].toInt() and 0xff
                }
                expected[y * plan.outputWidth + x] = legacyYuvToArgb(
                    sample(0, sx, sy),
                    sample(1, sx / 2, sy / 2),
                    sample(2, sx / 2, sy / 2)
                )
            }
        }
        assertArrayEquals(expected, actual)
        assertNull(CodecFramePlanner.convertToArgb(plan, layouts.take(2)) { _, _ -> 0 })
    }

    private fun legacyYuvToArgb(y: Int, u: Int, v: Int): Int {
        val yy = (y - 16).coerceAtLeast(0)
        val chromaU = u - 128
        val chromaV = v - 128
        val red = ((298 * yy + 409 * chromaV + 128) shr 8).coerceIn(0, 255)
        val green = ((298 * yy - 100 * chromaU - 208 * chromaV + 128) shr 8).coerceIn(0, 255)
        val blue = ((298 * yy + 516 * chromaU + 128) shr 8).coerceIn(0, 255)
        return (255 shl 24) or (red shl 16) or (green shl 8) or blue
    }
}
