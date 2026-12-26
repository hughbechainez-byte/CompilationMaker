package com.example.compilationmaker

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Opt-in comparison for two release APKs using the same test APK. Supply dense30.mp4
 * or dense60.mp4 in /data/local/tmp/CompilationQA with an initially blank bottom-left
 * counter showing 1, 2 and 3 at 23.37, 71.21 and 119.47 seconds. Retain renders for scoring.
 * Supply -e denseProfile FAST_REUSE to test the reuse profile. Default is FAST.
 */
@RunWith(AndroidJUnit4::class)
class DenseVideoParityTest {
    @Test fun verifyFastCutsAndRender(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val fps = args.getString("denseFps")?.toIntOrNull()
        assumeTrue(fps == 30 || fps == 60)
        val profile = args.getString("denseProfile") ?: "FAST"
        require(profile == "FAST" || profile == "FAST_REUSE")
        val hybrid = args.getString("denseMode") == "hybrid"
        val scanOnly = args.getString("denseMode") == "scan"
        val trials = (args.getString("denseTrials")?.toIntOrNull() ?: 1).coerceIn(1, 5)
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val dir = File(context.getExternalFilesDir(null), "dense-parity")
        check(dir.isDirectory || dir.mkdirs())
        val source = File.createTempFile("dense", ".mp4", context.cacheDir)
        val privateOutput = File(context.filesDir, "compilations/dense-${source.name}")
        try {
            val fd = instrument.uiAutomation.executeShellCommand("cat /data/local/tmp/CompilationQA/dense$fps.mp4")
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                source.outputStream().use { check(input.copyTo(it) > 0) }
            }
            val uri = Uri.fromFile(source)
            repeat(trials) { index ->
                val begin = SystemClock.elapsedRealtime()
                val plan = CanonicalScannerBridge(context, refinementLimit = 1, indexedRefinement = true)
                    .scan(uri, ScanWindow(0f, .8f, .1f, .2f), 30_000L, profile, { _, _, _ -> })
                val scanned = SystemClock.elapsedRealtime()
                val file = File(plan.reportPath)
                val report = JSONObject(file.readText()).put("scanMs", scanned - begin)
                report.put("requestedProfile", profile).put("trial", index).put("fixtureFps", fps)
                file.delete()
                val trace = File(dir, "trial-$index.json")
                trace.writeText(report.toString())
                assertEquals(listOf(1, 2, 3), plan.transitionSummaries.map { it.toNumber })
                assertEquals(3, plan.segments.size)
                val expected = listOf(23_370L, 71_210L, 119_470L)
                assertEquals(expected.size, plan.candidateTimestampsMs.size)
                plan.candidateTimestampsMs.zip(expected).forEach { (actual, target) ->
                    assertTrue("Expected $target, observed $actual", kotlin.math.abs(actual - target) <= 1_000 / fps!! + 1)
                }
                if (scanOnly) return@repeat
                val events = JSONArray()
                val exporting = SystemClock.elapsedRealtime()
                val output = VideoCompilationEngine(context).use { engine ->
                    engine.renderCompilation(
                        uri, plan.segments, ExportQuality.Low, ExportFormat.Mp4,
                        if (hybrid) TransitionStyle.Gradual else TransitionStyle.Instant,
                        outputFile = privateOutput, fastExport = !hybrid, hybridExport = hybrid,
                        exportTelemetry = { events.put(it) }, progress = { _, _ -> }
                    )
                }
                report.put("exportMs", SystemClock.elapsedRealtime() - exporting)
                    .put("events", events).put("durationMs", output.durationMs)
                trace.writeText(report.toString())
                output.file.copyTo(File(dir, "trial-$index.mp4"), overwrite = true)
                assertTrue(kotlin.math.abs(output.durationMs - 120_000L) <= 100L)
                assertEquals("verified_final_export", events.getJSONObject(events.length() - 1).getString("event"))
            }
        } finally {
            source.delete()
            privateOutput.delete()
        }
    }
}
