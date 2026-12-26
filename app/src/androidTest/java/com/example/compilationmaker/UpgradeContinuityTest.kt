package com.example.compilationmaker

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Same test APK runs before and after adb install -r. Keep calls compatible with public 0.17.90. */
@RunWith(AndroidJUnit4::class)
class UpgradeContinuityTest {
    @Test fun settingsAndDenseCutsSurviveUpgrade(): Unit = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("upgradePhase")
        assumeTrue(phase == "seed" || phase == "check")
        val seed = phase == "seed"
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        if (seed) assertEquals(96L, pkg.longVersionCode) else assertTrue(pkg.longVersionCode >= 100)
        val key = "af306cde-6296-4f07-b26d-6186f94ec26d"
        val custom = ScanWindow(.1f, .65f, .15f, .2f)
        val area = SavedScanArea(context.getSharedPreferences("roi_prefs", 0))
        val options = context.getSharedPreferences("scan_options", 0)
        val queue = BatchQueue(context)
        val history = LocalPerformanceHistory(context)
        val profile = "FAST_TURBO_45"
        val plan = BatchPlan("upgrade", listOf(BatchItem(UUID.fromString(key), "content://media/external/video/media/1",
            "pending.mp4", "pending.mp4")), custom.toAreaJson(), profile, 0, 0, 0, fastExport = true)
        if (seed) {
            area.save(custom)
            check(options.edit().putString("profile", profile).putLong("qaInstalled", pkg.firstInstallTime).commit())
            queue.remember(plan) // Persist an unsubmitted plan. No synthetic work is enqueued.
            history.record(PerformanceHistoryEntry(key, profile, PerformanceWorkload(
                0, 0, 0, "video/avc", "none", "Low", "Mp4", "Instant", true, true, false, 1, 0),
                1000L, 500L, 1500L, "transcoded", 96, System.currentTimeMillis()))
        }
        assertEquals(pkg.firstInstallTime, options.getLong("qaInstalled", -1))
        assertEquals(custom, area.load(null))
        assertEquals(profile, options.getString("profile", null))
        assertEquals(plan, queue.focused())
        assertNull(queue.result(UUID.fromString(key)))
        assertEquals(1500L, history.snapshot().single { it.executionId == key }.totalMs)
        Log.i("DenseQA", "phase=$phase code=${pkg.longVersionCode} ROI/profile/pending plan/history OK")
        for (fps in listOf(30, 60)) {
            val video = File(context.cacheDir, "upgrade-$fps.mp4")
            val reference = File(context.filesDir, "qa-cuts-$fps.txt")
            try {
                val fd = instrument.uiAutomation.executeShellCommand("cat /data/local/tmp/CompilationQA/upgrade-$fps.mp4")
                ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                    video.outputStream().use { check(input.copyTo(it) > 0) }
                }
                repeat(4) { trial ->
                    val start = SystemClock.elapsedRealtime()
                    val result = CanonicalScannerBridge(context, refinementLimit = 1, indexedRefinement = true)
                        .scan(Uri.fromFile(video), defaultScanArea, 30_000L, "FAST_REUSE", { _, _, _ -> })
                    val elapsed = SystemClock.elapsedRealtime() - start
                    val report = File(result.reportPath)
                    val metrics = JSONObject(report.readText()).getJSONObject("metrics")
                    report.delete()
                    val diag = metrics.optJSONObject("diagnostics") ?: JSONObject()
                    val marks = result.transitionSummaries.map { it.actualFramePtsMs }
                    val values = result.transitionSummaries.map { it.toNumber }
                    val cuts = result.segments.map { it.startMs to it.endMs }
                    val summary = "$values $marks $cuts"
                    val counts = listOf("refinementDeferredWindows", "refinementForwardFills",
                        "refinementForwardFillsUnused", "ocrWorkMs", "frameFetchWorkMs", "thresholdMemoHits",
                        "ocrCoarseInferences", "ocrBinaryInferences", "ocrConfirmationInferences",
                        "ocrRetryInferences").joinToString(" ") { "$it=${diag.optLong(it, 0)}" }
                    Log.i("DenseQA", "phase=$phase fps=$fps trial=$trial ms=$elapsed " +
                        "ocr=${metrics.getInt("ocrInferenceCount")} cuts=$summary $counts")
                    assertEquals(listOf(1, 2), values)
                    assertEquals(listOf(30_000L, 75_000L), marks)
                    assertEquals(listOf(20_000L to 60_000L, 65_000L to 105_000L), cuts)
                    if (seed && trial == 0) reference.writeText(summary)
                    assertEquals(reference.readText(), summary)
                }
            } finally {
                video.delete()
            }
        }
    }
}
