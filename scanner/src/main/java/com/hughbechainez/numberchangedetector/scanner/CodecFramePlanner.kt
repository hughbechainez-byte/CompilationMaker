package com.hughbechainez.numberchangedetector.scanner

import kotlin.math.ceil
import kotlin.math.floor

internal data class CodecCrop(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal data class CodecPlaneLayout(
    val position: Int,
    val rowStride: Int,
    val pixelStride: Int
)

internal data class CodecPixel(val x: Int, val y: Int)

internal data class CodecFramePlan(
    val crop: CodecCrop,
    val rotationDegrees: Int,
    val uprightWidth: Int,
    val uprightHeight: Int,
    val scaledWidth: Int,
    val scaledHeight: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val outputWidth: Int get() = right - left
    val outputHeight: Int get() = bottom - top

    // Scale the native ROI with Android's filtered bitmap resize. Only integral
    // ratios preserve the full frame's crop boundaries and sampling grid.
    fun nativeRoiForFiltering(): CodecFramePlan? {
        val factor = uprightWidth / scaledWidth
        if (factor < 2 || factor * scaledWidth != uprightWidth || factor * scaledHeight != uprightHeight) return null
        if (outputWidth.toLong() * outputHeight * factor * factor > 262_144L) return null
        return copy(
            scaledWidth = uprightWidth, scaledHeight = uprightHeight,
            left = left * factor, top = top * factor, right = right * factor, bottom = bottom * factor
        )
    }

    fun codedPixel(outputX: Int, outputY: Int): CodecPixel {
        val uprightX = ((left + outputX).toLong() * uprightWidth / scaledWidth).toInt()
        val uprightY = ((top + outputY).toLong() * uprightHeight / scaledHeight).toInt()
        val (codedX, codedY) = when (rotationDegrees) {
            0 -> uprightX to uprightY
            90 -> uprightY to (uprightWidth - 1 - uprightX)
            180 -> (uprightWidth - 1 - uprightX) to (uprightHeight - 1 - uprightY)
            270 -> (uprightHeight - 1 - uprightY) to uprightX
            else -> error("Unsupported rotation: $rotationDegrees")
        }
        return CodecPixel(crop.left + codedX, crop.top + codedY)
    }
}

/** Pure codec-frame geometry and YUV conversion helpers. No Android codec types are used here. */
internal object CodecFramePlanner {
    const val MAX_FORWARD_REUSE_US = 2_500_000L
    const val PTS_TOLERANCE_US = 999L

    fun plan(
        crop: CodecCrop,
        targetWidthPx: Int,
        rotationDegrees: Int,
        roi: ScanWindow? = null,
        minimumWidthPx: Int = 64
    ): CodecFramePlan? {
        if (crop.width <= 0 || crop.height <= 0 ||
            (rotationDegrees != 0 && rotationDegrees != 90 && rotationDegrees != 180 && rotationDegrees != 270)
        ) return null
        val uprightWidth = if (rotationDegrees == 90 || rotationDegrees == 270) crop.height else crop.width
        val uprightHeight = if (rotationDegrees == 90 || rotationDegrees == 270) crop.width else crop.height
        val scaledWidth = targetWidthPx.coerceAtLeast(minimumWidthPx)
        val scaledHeight = maxOf(1, (uprightHeight.toFloat() * scaledWidth / uprightWidth).toInt())
        val normalized = (roi ?: ScanWindow(0f, 0f, 1f, 1f)).normalized()
        val left = floor(scaledWidth * normalized.xFraction).toInt().coerceIn(0, scaledWidth - 1)
        val top = floor(scaledHeight * normalized.yFraction).toInt().coerceIn(0, scaledHeight - 1)
        val right = ceil(scaledWidth * (normalized.xFraction + normalized.widthFraction))
            .toInt().coerceIn(left + 1, scaledWidth)
        val bottom = ceil(scaledHeight * (normalized.yFraction + normalized.heightFraction))
            .toInt().coerceIn(top + 1, scaledHeight)
        return CodecFramePlan(
            crop = crop,
            rotationDegrees = rotationDegrees,
            uprightWidth = uprightWidth,
            uprightHeight = uprightHeight,
            scaledWidth = scaledWidth,
            scaledHeight = scaledHeight,
            left = left,
            top = top,
            right = right,
            bottom = bottom
        )
    }

    fun shouldForwardReuse(
        primed: Boolean,
        dirty: Boolean,
        inputEos: Boolean,
        targetUs: Long,
        lastEmittedPtsUs: Long
    ): Boolean = primed && !dirty && !inputEos && targetUs > lastEmittedPtsUs &&
        targetUs - lastEmittedPtsUs <= MAX_FORWARD_REUSE_US

    fun ptsMatches(presentationTimeUs: Long, targetUs: Long, requireExact: Boolean = false): Boolean =
        if (requireExact) {
            presentationTimeUs == targetUs
        } else if (presentationTimeUs >= targetUs) {
            presentationTimeUs - targetUs <= PTS_TOLERANCE_US
        } else {
            targetUs - presentationTimeUs <= PTS_TOLERANCE_US
        }

    fun planeOffset(
        layout: CodecPlaneLayout,
        crop: CodecCrop,
        sampleX: Int,
        sampleY: Int,
        chroma: Boolean = false
    ): Int {
        val xRelative = sampleX - crop.left
        val yRelative = sampleY - crop.top
        val planeX = if (chroma) xRelative / 2 else xRelative
        val planeY = if (chroma) yRelative / 2 else yRelative
        return layout.position + planeY * layout.rowStride + planeX * layout.pixelStride
    }

    inline fun convertToArgb(
        plan: CodecFramePlan,
        layouts: List<CodecPlaneLayout>,
        readByte: (planeIndex: Int, offset: Int) -> Int
    ): IntArray? {
        if (layouts.size < 3) return null
        val yLayout = layouts[0]
        val uLayout = layouts[1]
        val vLayout = layouts[2]
        // Keep the same integer sampling grid, but divide once per axis coordinate.
        val columns = IntArray(plan.outputWidth) { x ->
            ((plan.left + x).toLong() * plan.uprightWidth / plan.scaledWidth).toInt()
        }
        val pixels = IntArray(plan.outputWidth * plan.outputHeight)
        for (y in 0 until plan.outputHeight) {
            val uprightY = ((plan.top + y).toLong() * plan.uprightHeight / plan.scaledHeight).toInt()
            for (x in 0 until plan.outputWidth) {
                val uprightX = columns[x]
                val codedX: Int
                val codedY: Int
                when (plan.rotationDegrees) {
                    0 -> {
                        codedX = uprightX
                        codedY = uprightY
                    }
                    90 -> {
                        codedX = uprightY
                        codedY = plan.uprightWidth - 1 - uprightX
                    }
                    180 -> {
                        codedX = plan.uprightWidth - 1 - uprightX
                        codedY = plan.uprightHeight - 1 - uprightY
                    }
                    270 -> {
                        codedX = plan.uprightHeight - 1 - uprightY
                        codedY = uprightX
                    }
                    else -> error("Unsupported rotation: ${plan.rotationDegrees}")
                }
                val sampleX = plan.crop.left + codedX
                val sampleY = plan.crop.top + codedY
                val yValue = readByte(0, planeOffset(yLayout, plan.crop, sampleX, sampleY))
                val uValue = readByte(1, planeOffset(uLayout, plan.crop, sampleX, sampleY, chroma = true))
                val vValue = readByte(2, planeOffset(vLayout, plan.crop, sampleX, sampleY, chroma = true))
                pixels[y * plan.outputWidth + x] = yuvToArgb(yValue, uValue, vValue)
            }
        }
        return pixels
    }

    fun yuvToArgb(y: Int, u: Int, v: Int): Int {
        val yy = (y - 16).coerceAtLeast(0)
        val chromaU = u - 128
        val chromaV = v - 128
        val red = ((298 * yy + 409 * chromaV + 128) shr 8).coerceIn(0, 255)
        val green = ((298 * yy - 100 * chromaU - 208 * chromaV + 128) shr 8).coerceIn(0, 255)
        val blue = ((298 * yy + 516 * chromaU + 128) shr 8).coerceIn(0, 255)
        return (255 shl 24) or (red shl 16) or (green shl 8) or blue
    }
}

internal fun useCodecForExactFrame(previousExactMs: Long?, timeMs: Long): Boolean {
    val previous = previousExactMs ?: return false
    val gap = timeMs - previous
    return gap in 1L..200L
}

internal fun sparseCodecBracket(timesMs: List<Long>, wholeMilliseconds: Boolean): Boolean {
    if (!wholeMilliseconds || timesMs.size !in 3..512) return false
    val presentationOrder = timesMs.sorted()
    return (1 until presentationOrder.size).all { presentationOrder[it] - presentationOrder[it - 1] > 200L }
}

// A resize can lose a narrow digit in a multi-digit overlay. Keep the original
// exact-frame reader for ambiguous starts, jumps and multi-digit transitions.
internal fun TransitionBracket.supportsFilteredRefinement(): Boolean =
    fromNumber != null && fromNumber in 0..8 && toNumber == fromNumber + 1
