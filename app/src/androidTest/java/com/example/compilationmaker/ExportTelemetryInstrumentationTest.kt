package com.example.compilationmaker

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run only with the generated 60-frame-GOP fixture staged in disposable Android QA. */
@RunWith(AndroidJUnit4::class)
class ExportTelemetryInstrumentationTest {
    @Test fun exactAndRequestedCopyReportVerifiedFinalTracks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val runId = UUID.randomUUID()
        val source = File(context.cacheDir, "qa-source-$runId.mp4")
        val outputDir = File(context.filesDir, "compilations").apply { mkdirs() }
        val exact = File(outputDir, "qa-exact-$runId.mp4")
        val copy = File(outputDir, "qa-copy-$runId.mp4")
        try {
            val fd = instrumentation.uiAutomation.executeShellCommand(
                "cat /data/local/tmp/CompilationQA/synthetic-exact-gop60.mp4"
            )
            val copied = ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            assertTrue("The generated test fixture must be staged", copied > 1_000_000L)
            runBlocking {
                withTimeout(90_000) {
                    // One-second GOPs, 48 kHz AAC. Preserve aligned, near-sync and short cuts.
                    val unaligned = SegmentWindow(1_500L, 3_000L)
                    val probes = listOf(
                        unaligned, SegmentWindow(3_000L, 5_000L),
                        SegmentWindow(5_980L, 7_000L), SegmentWindow(7_500L, 7_900L)
                    )
                    assertEquals(setOf(unaligned), probeTrimPrefixes(context, Uri.fromFile(source), probes))
                    val aligned = listOf(SegmentWindow(1_000L, 3_000L), SegmentWindow(6_000L, 9_000L))
                    val input = Uri.fromFile(source)
                    val copyPlan = requireNotNull(AlignedVideoCopy.probe(context, input, aligned).plan)
                    assertEquals("start_not_exact_sync", AlignedVideoCopy.probe(
                        context, input, listOf(aligned.first(), SegmentWindow(6_001L, 9_000L))
                    ).reason)
                    assertEquals("end_not_exact_sync", AlignedVideoCopy.probe(
                        context, input, listOf(SegmentWindow(1_000L, 2_999L))
                    ).reason)
                    val ordinary = listOf(SegmentWindow(1_500L, 9_500L))
                    val gops = requireNotNull(planGops(context, input, ordinary))
                    assertEquals(7_000_000L, gops.interiorUs)
                    assertEquals(500_000L, gops.windows.single().prefixUs)
                    assertEquals(500_000L, gops.windows.single().suffixUs)
                    assertTrue(requireNotNull(planGops(context, input, aligned)).aligned)
                    verifyPacketRejections()
                    VideoCompilationEngine(context).use { engine ->
                        suspend fun run(
                            requestCopy: Boolean,
                            file: File,
                            windows: List<SegmentWindow> = aligned.take(1)
                        ): Pair<VerifiedCompilationOutput, JSONObject> {
                            val events = mutableListOf<JSONObject>()
                            val result = engine.renderCompilation(
                                sourceUri = Uri.fromFile(source),
                                segments = windows,
                                quality = ExportQuality.Medium,
                                format = ExportFormat.Mp4,
                                transitionStyle = TransitionStyle.Instant,
                                outputFile = file,
                                fastExport = requestCopy,
                                exportTelemetry = { events += it },
                                progress = { _, _ -> }
                            )
                            assertEquals(1, events.count { it.optString("event") == "verified_final_export" })
                            if (requestCopy) assertTrue(events.any {
                                it.optString("mode") == "stream_copy" && it.optString("event") == "started"
                            })
                            return result to events.single { it.optString("event") == "verified_final_export" }
                        }

                        val (exactOutput, exactEvent) = run(false, exact)
                        assertTrue("Exact output duration", kotlin.math.abs(exactOutput.durationMs - 2_000L) <= 50)
                        assertEquals("exact", exactEvent.getString("requestedMode"))
                        assertEquals("transcoded", exactEvent.getString("actualVideoMethod"))
                        assertEquals(0, exactEvent.getInt("streamCopyClips"))

                        val (copyOutput, copyEvent) = run(true, copy)
                        assertTrue("Copy-request output duration", kotlin.math.abs(copyOutput.durationMs - 2_000L) <= 50)
                        assertEquals("final", copyEvent.getString("scope"))
                        assertTrue(copyEvent.getString("requestedMode") in setOf("stream_copy", "exact"))
                        val finalMethod = copyEvent.getString("actualVideoMethod")
                        assertEquals(if (finalMethod == "copy") 1 else 0, copyEvent.getInt("streamCopyClips"))
                        if (finalMethod == "copy") {
                            assertEquals("exact_sync_edges", copyEvent.getString("routeReason"))
                            assertTrue(copyEvent.optString("videoEncoderName").isBlank())
                            assertFalse(copyEvent.getBoolean("encoderInvokedDespiteCopyRequest"))
                        }
                        // A positive first cut and a later join must both preserve the source packet.
                        val (joined, joinedEvent) = run(true, copy, aligned)
                        assertEquals("exact_sync_edges", joinedEvent.getString("routeReason"))
                        assertEquals(2, joinedEvent.getInt("streamCopyClips"))
                        assertTrue(AlignedVideoCopy.verify(
                            copyPlan, joined.file, joined.durationMs, joinedEvent.getString("actualVideoMethod"),
                            joinedEvent.getString("actualAudioMethod")
                        ))

                        val (_, fallback) = run(true, copy, listOf(unaligned))
                        assertEquals("start_not_exact_sync", fallback.getString("routeReason"))
                        assertEquals("transcoded", fallback.getString("actualVideoMethod"))
                        assertEquals(0, fallback.getInt("streamCopyClips"))
                        assertEquals(0L, fallback.getLong("copiedVideoBytes"))
                        assertTrue(fallback.getLong("encodedVideoBytes") > 0L)
                        assertEquals(300L, joinedEvent.getLong("copiedVideoPackets"))
                        assertEquals(0L, joinedEvent.getLong("encodedVideoPackets"))
                        val (ordinaryOutput, event) = run(true, copy, ordinary)
                        assertTrue(kotlin.math.abs(ordinaryOutput.durationMs - 8_000L) <= 50L)
                        assertEquals(7_000_000L, event.getLong("gopInteriorUs"))
                        assertEquals("transcoded", event.getString("actualVideoMethod"))
                        assertEquals(480L, event.getLong("encodedVideoPackets"))
                        assertEquals(0L, event.getLong("copiedVideoPackets"))
                        assertTrue(event.getInt("exportAttempts") >= 1)
                        if (android.os.Build.VERSION.SDK_INT >= 31) {
                            assertTrue(event.getBoolean("directVideo") || event.getInt("exportAttempts") >= 2)
                        }
                        if (gops.candidate() == "eligible" && android.os.Build.VERSION.SDK_INT >= 31) {
                            val report = GopSplice.exercise(context, input, gops, engine)
                            if (report.has("rejected")) assertTrue(report.getJSONArray("rejected").length() > 0)
                            else {
                                assertEquals(420L, report.getLong("copiedVideoPackets"))
                                assertEquals(60L, report.getLong("encodedVideoPackets"))
                                assertTrue(report.getLong("copiedAudioPackets") > 0L)
                            }
                        }
                    }
                }
            }
        } finally {
            // Remove only app-private copies created by this test.
            exact.delete()
            copy.delete()
            source.delete()
        }
    }

    private fun verifyPacketRejections() {
        fun packet(value: Int) = java.nio.ByteBuffer.wrap(byteArrayOf(value.toByte()))
        fun ledger() = GopSplice.Ledger().apply {
            append(0L, packet(1), true)
            append(16_667L, packet(2), false)
            verify(0L, packet(1), true)
        }
        ledger().apply { verify(16_667L, packet(2), false); finish() }
        assertTrue(runCatching { ledger().finish() }.isFailure)
        assertTrue(runCatching { ledger().append(16_666L, packet(3), false) }.isFailure)
        assertTrue(runCatching { ledger().verify(20_000L, packet(2), false) }.isFailure)
        assertTrue(runCatching {
            ledger().apply { verify(16_667L, packet(3), false); finish() }
        }.isFailure)
    }
}
