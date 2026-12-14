package com.example.compilationmaker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportTelemetryTest {
    @Test
    fun namesMedia3_1_9_3ConversionAndOptimizationConstants() {
        assertEquals("na", ExportTelemetry.conversionName(0))
        assertEquals("transcoded", ExportTelemetry.conversionName(1))
        assertEquals("transmuxed", ExportTelemetry.conversionName(2))
        assertEquals("transmuxed_and_transcoded", ExportTelemetry.conversionName(3))
        assertEquals("unknown_9", ExportTelemetry.conversionName(9))
        assertEquals("none", ExportTelemetry.optimizationName(0))
        assertEquals("succeeded", ExportTelemetry.optimizationName(1))
        assertEquals("abandoned_trim_and_transcoding_transformation_requested", ExportTelemetry.optimizationName(3))
        assertEquals("failed_format_mismatch", ExportTelemetry.optimizationName(6))
    }

    @Test
    fun copyRequiresTransmuxAndNoVideoEncoder() {
        assertEquals("copy", ExportTelemetry.actualVideoMethod(2, null))
        assertEquals("copy", ExportTelemetry.actualVideoMethod(2, ""))
        assertEquals("transcoded", ExportTelemetry.actualVideoMethod(2, "c2.android.avc.encoder"))
        assertEquals("transcoded", ExportTelemetry.actualVideoMethod(1, "OMX.qcom.video.encoder.avc"))
        assertEquals("mixed", ExportTelemetry.actualVideoMethod(3, null))
        assertEquals("unknown", ExportTelemetry.actualVideoMethod(null, null))
    }

    @Test
    fun annotationRecordsThatAStreamCopyRequestStillTranscoded() {
        val details = JSONObject()
            .put("videoConversionProcess", 1)
            .put("audioConversionProcess", 2)
            .put("videoEncoderName", "c2.android.avc.encoder")
            .put("optimizationResult", 3)
        ExportTelemetry.annotate(details, "stream_copy", "composition")
        assertEquals("stream_copy", details.getString("requestedMode"))
        assertEquals("transcoded", details.getString("actualVideoMethod"))
        assertEquals("transmuxed", details.getString("actualAudioMethod"))
        assertEquals("abandoned_trim_and_transcoding_transformation_requested", details.getString("optimizationResultName"))
        assertTrue(details.getBoolean("encoderInvokedDespiteCopyRequest"))
        ExportTelemetry.annotate(details.put("videoConversionProcess", 2).put("videoEncoderName", ""), "stream_copy", "clip")
        assertEquals("copy", details.getString("actualVideoMethod"))
        assertFalse(details.getBoolean("encoderInvokedDespiteCopyRequest"))
    }

    @Test
    fun unknownCopyAttemptDoesNotInventEncoderOrCount() {
        val details = JSONObject()
        ExportTelemetry.annotate(details, "stream_copy", "composition")
        assertFalse(details.getBoolean("encoderInvokedDespiteCopyRequest"))
        assertFalse(details.getBoolean("copyRequestMethodMismatch"))
        assertEquals(ExportTelemetry.ClipCounts(), ExportTelemetry.directCounts(details, 4))
    }

    @Test
    fun countsOnlyDescribeVerifiedFinalOutput() {
        fun method(name: String) = JSONObject().put("actualVideoMethod", name)
        val attempted = method("copy").put("event", "completed")
        val events = JSONArray().put(attempted)
        assertEquals(null, ExportTelemetry.verifiedFinal(events))
        val final = method("transcoded").put("event", "verified_final_export")
        events.put(final)
        assertEquals(final, ExportTelemetry.verifiedFinal(events))
        assertEquals(ExportTelemetry.ClipCounts(2, 0), ExportTelemetry.directCounts(method("copy"), 2))
        assertEquals(ExportTelemetry.ClipCounts(1, 1),
            ExportTelemetry.concatCounts(method("copy"), listOf(method("copy"), method("mixed"))))
        assertEquals(ExportTelemetry.ClipCounts(),
            ExportTelemetry.concatCounts(method("transcoded"), listOf(method("copy"), method("mixed"))))
        assertEquals("mixed", ExportTelemetry.concatOutcome(method("copy"), listOf(method("copy"), method("transcoded"))))
        assertEquals("transcoded", ExportTelemetry.concatOutcome(method("copy"), listOf(method("transcoded"))))
        assertEquals("unknown", ExportTelemetry.concatOutcome(method("copy"), listOf(method("unknown"))))
    }
}
