package com.example.compilationmaker

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportRoutingTest {
    @Test fun fastSdQualityFloorNeverReducesAnExplicitTargetOrGuessesUnknownRates() {
        assertEquals(738720, fastSdBitrate(480, 270, 30f, -1))
        assertEquals(2176214, fastSdBitrate(582, 328, 60f, -1))
        assertEquals(3000000, fastSdBitrate(582, 328, 60f, 3000000))
        assertEquals(null, fastSdBitrate(480, 270, -1f, -1))
        assertEquals(null, fastSdBitrate(480, 270, Float.NaN, -1))
        assertEquals(null, fastSdBitrate(1280, 720, 60f, -1))
    }

    private val cuts = listOf(SegmentWindow(1_000, 61_000), SegmentWindow(65_000, 125_000))

    private fun direct(
        sdk: Int = 31, format: ExportFormat = ExportFormat.Mp4,
        style: TransitionStyle = TransitionStyle.Instant, segments: List<SegmentWindow> = cuts,
        durationMs: Long = 120_000, fast: Boolean = true, hybrid: Boolean = false
    ) = canTryDirectVideo(sdk, format, style, segments, durationMs, fast, hybrid)

    @Test fun positiveFirstCutIsRequiredOnlyForFast() {
        val zero = listOf(SegmentWindow(0, 60_000), cuts.last())
        assertTrue(direct())
        assertFalse(direct(segments = zero))
        assertTrue(direct(segments = zero, fast = false))
        assertTrue(direct(fast = false))
        assertFalse(direct(hybrid = true))
        assertFalse(direct(hybrid = true, fast = false))
    }

    @Test fun directRetainsTheStandardFormatAndWorkloadGuards() {
        assertFalse(direct(sdk = 30))
        assertFalse(direct(format = ExportFormat.Mov))
        assertFalse(direct(format = ExportFormat.Webm))
        assertFalse(direct(style = TransitionStyle.Gradual))
        assertFalse(direct(segments = listOf(SegmentWindow(1, 120_001))))
        assertFalse(direct(durationMs = 119_999))
    }

    @Test fun forcedFastStillReportsTheRequestAndActualTranscode() {
        val details = JSONObject().put("videoConversionProcess", 1).put("audioConversionProcess", 2)
        ExportTelemetry.annotate(details, ExportRoute.FastExact.requestedMode, "composition")
        assertEquals("stream_copy", details.getString("requestedMode"))
        assertTrue(details.getBoolean("copyRequestMethodMismatch"))
        assertEquals("transcoded", details.getString("actualVideoMethod"))
        assertEquals("transmuxed", details.getString("actualAudioMethod"))
        assertEquals(ExportTelemetry.ClipCounts(), ExportTelemetry.directCounts(details, cuts.size))
    }

    @Test fun probeRequiresTwoVerifiedMismatchTranscodesAndMoreWork() {
        fun clip(process: Int, optimization: Int) = JSONObject()
            .put("videoConversionProcess", process).put("optimizationResult", optimization)
            .also { ExportTelemetry.annotate(it, "hybrid", "clip") }
        val failed = clip(1, 6)
        assertFalse(shouldProbeTrimPrefixes(listOf(failed), 4))
        assertFalse(shouldProbeTrimPrefixes(listOf(failed, failed), 2))
        assertTrue(shouldProbeTrimPrefixes(listOf(failed, failed), 3))
        assertFalse(shouldProbeTrimPrefixes(listOf(failed, failed, failed), 4))
        for (other in listOf(clip(3, 1), clip(2, 2), clip(1, 5), clip(2, 6), JSONObject())) {
            assertFalse(shouldProbeTrimPrefixes(listOf(failed, other), 4))
            assertFalse(shouldProbeTrimPrefixes(listOf(other, failed), 4))
        }
    }

    @Test fun alignedAmbiguousAndNearAacCutsRetainHybridOptimization() {
        fun prefix(
            start: Long = 1_500_000, end: Long = 3_000_000,
            next: Long = 2_000_000, first: Long = start
        ) = needsTrimPrefix(start, end, next, first, 21_334)
        assertTrue(prefix())
        assertFalse(prefix(start = 0))
        assertFalse(prefix(start = 2_000_000))
        assertFalse(prefix(first = 2_000_000))
        assertFalse(prefix(first = -1))
        assertFalse(prefix(next = -1))
        assertFalse(prefix(end = 2_000_000))
        assertFalse(prefix(start = 1_978_666))
        assertTrue(prefix(start = 1_978_665))
    }
}
