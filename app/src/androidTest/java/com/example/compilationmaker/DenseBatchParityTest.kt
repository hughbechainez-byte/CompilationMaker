package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Use -e denseBatch true on an idle lab install with automatic saving off.
 * The same test APK exercises the installed .88 or .89 worker. */
@RunWith(AndroidJUnit4::class)
class DenseBatchParityTest {
    private val rates = listOf(30, 60, 30, 60)

    @Test fun sustainedFastBatch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("denseBatch") == "true")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        check(!CompletionAutomation(context).options().autoSave) { "This lab requires automatic saving off" }
        @Suppress("DEPRECATION")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        val id = UUID.randomUUID().toString()
        val dir = File(checkNotNull(context.getExternalFilesDir(null)), "dense-batch/$id")
        check(dir.mkdirs())
        val outputs = File(context.filesDir, "compilations")
        check(outputs.isDirectory || outputs.mkdirs())
        val sources = rates.indices.map { File(context.cacheDir, "dense-$id-$it.mp4") }
        val items = sources.mapIndexed { i, source ->
            BatchItem(UUID.randomUUID(), Uri.fromFile(source).toString(), "dense${rates[i]}-$i.mp4",
                File(outputs, "dense-$id-$i.mp4").absolutePath)
        }
        val plan = BatchPlan(id, items, ScanWindow(0f, .8f, .1f, .2f).toAreaJson(), "FAST",
            ExportQuality.Low.ordinal, ExportFormat.Mp4.ordinal, TransitionStyle.Instant.ordinal,
            continuous = true, parallelism = 2, indexedRefinement = true, fastExport = true, hybridExport = false)
        val queue = BatchQueue(context)
        val manager = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences("batch_queue", Context.MODE_PRIVATE)
        val scans = File(context.filesDir, "scan_reports")
        val existing = scans.list().orEmpty().toSet()
        val run = JSONObject().put("batchId", id).put("versionCode", version).put("workerId", plan.workerId.toString())
        var enqueued = false
        var finished = false
        try {
            rates.forEachIndexed { i, fps ->
                if (i < 2) {
                    val fd = instrument.uiAutomation.executeShellCommand("cat /data/local/tmp/CompilationQA/dense$fps.mp4")
                    ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                        sources[i].outputStream().use { check(input.copyTo(it) > 0) }
                    }
                } else sources[i - 2].copyTo(sources[i])
            }
            // Stay foreground without changing the user's focused batch or completion preferences.
            ActivityScenario.launch(MainActivity::class.java).use {
                check(prefs.edit().putString("plan:$id", plan.json()).commit())
                val start = SystemClock.elapsedRealtime()
                enqueued = true
                queue.ensureEnqueued(plan)
                while (SystemClock.elapsedRealtime() - start < 900_000L) {
                    val info = manager.getWorkInfoById(plan.workerId).get(15, TimeUnit.SECONDS)
                    if (info != null && info.state.isFinished) {
                        finished = true
                        run.put("workerState", info.state.name).put("enqueueToTerminalMs", SystemClock.elapsedRealtime() - start)
                        break
                    }
                    SystemClock.sleep(100)
                }
            }
            val files = File(context.filesDir, "benchmarks").listFiles().orEmpty()
            fun capture(suffix: String, name: String): JSONObject? {
                val file = files.singleOrNull { it.name.endsWith("-$suffix.json") } ?: return null
                file.copyTo(File(dir, "$name.json"))
                return JSONObject(file.readText())
            }
            val summary = capture("batch-${plan.workerId}", "batch-summary")
            val jobs = items.mapIndexed { i, item -> capture(item.id.toString(), "job-$i") }
            val rows = JSONArray()
            items.forEachIndexed { i, item ->
                val result = queue.result(item.id)
                rows.put(JSONObject().put("index", i).put("fps", rates[i]).put("jobId", item.id.toString())
                    .put("outcome", result?.outcome?.name).put("detail", result?.detail))
            }
            run.put("items", rows)
            val reports = scans.listFiles().orEmpty().filter { it.name !in existing && it.extension == "json" }
                .mapNotNull { file ->
                    val report = JSONObject(file.readText())
                    val index = items.indexOfFirst { it.uri == report.optString("sourceUri") }
                    if (index < 0) null else {
                        file.copyTo(File(dir, "scan-$index.json"))
                        index to report
                    }
                }.toMap()
            assertEquals(WorkInfo.State.SUCCEEDED.name, run.optString("workerState", "timeout"))
            var duration = 0L
            items.forEachIndexed { i, item ->
                val result = queue.result(item.id)
                assertEquals("Item $i: ${result?.detail}", BatchOutcome.SAVED, result?.outcome)
                val job = checkNotNull(jobs[i]) { "Missing unique benchmark for item $i" }
                val report = checkNotNull(reports[i]) { "Missing scan for item $i" }
                verifyJob(job, report, item, rates[i], id)
                duration += report.getLong("videoDurationMs")
            }
            val wall = run.getLong("enqueueToTerminalMs")
            run.put("processedSourceDurationMs", duration).put("enqueueToTerminalThroughput", duration.toDouble() / wall)
            if (version >= 95 || summary != null) {
                checkNotNull(summary) { "Missing .89 batch summary" }
                assertEquals("batch_summary", summary.getString("recordType"))
                assertEquals(id, summary.getString("batchId"))
                assertEquals("completed", summary.getString("status"))
                assertEquals(2, summary.getInt("scanLanes"))
                assertEquals(2, summary.getInt("peakScanSlots"))
                assertTrue(summary.getInt("peakActiveItems") in 2..summary.getInt("activeLimit"))
                assertTrue(summary.getInt("activeLimit") in 2..3)
                assertEquals(items.size, summary.getInt("saved"))
                assertEquals(items.size, summary.getInt("finishedThisAttempt"))
                assertEquals(0, summary.getInt("unfinished"))
                assertEquals(duration, summary.getLong("processedSourceDurationMs"))
                val batchMs = summary.getLong("batchWallMs")
                assertTrue(batchMs in 1L..wall)
                assertEquals(duration.toDouble() / batchMs, summary.getDouble("batchThroughput"), 1e-6)
            }
            run.put("verified", true)
        } finally {
            File(dir, "run.json").writeText(run.toString(2))
            if (enqueued && !finished) manager.cancelWorkById(plan.workerId).result.get(15, TimeUnit.SECONDS)
            if (!enqueued || finished) {
                sources.forEach { it.delete() }
                val edit = prefs.edit().remove("plan:$id").remove("submitted:$id")
                items.forEach { item ->
                    File(item.path).delete()
                    edit.remove("result:${item.id}")
                }
                check(edit.commit())
            }
        }
    }

    private fun verifyJob(job: JSONObject, report: JSONObject, item: BatchItem, fps: Int, batchId: String) {
        assertEquals(batchId, job.getString("batchId"))
        assertEquals(item.id.toString(), job.getString("jobId"))
        assertEquals("FAST", job.getString("profile"))
        assertEquals(30_000L, job.getLong("checkpointIntervalMs"))
        assertEquals(1, job.getInt("refinementLaneLimit"))
        assertTrue(job.getBoolean("indexedRefinement") && job.getBoolean("fastExportRequested"))
        assertTrue(job.getBoolean("success"))
        assertEquals("SUCCEEDED", job.getString("outcome"))
        val verified = job.getJSONObject("finalExport")
        assertEquals("verified_final_export", verified.getString("event"))
        assertTrue(verified.getString("actualVideoMethod") != "verified_reuse")
        assertTrue(File(item.path).length() > 0)
        assertTrue(abs(job.getLong("outputDurationMs") - 120_000L) <= 100L)
        val marks = report.getJSONArray("transitionMarks")
        val windows = job.getJSONArray("clipWindows")
        assertEquals(3, marks.length())
        assertEquals(3, windows.length())
        listOf(23_370L, 71_210L, 119_470L).forEachIndexed { i, target ->
            val mark = marks.getJSONObject(i)
            assertEquals(i + 1, mark.getInt("toNumber"))
            val actual = mark.getLong("actualFramePtsMs")
            assertTrue("Expected $target, observed $actual at $fps fps", abs(actual - target) <= 1_000 / fps + 1)
            assertEquals(actual - 10_000L, windows.getJSONObject(i).getLong("startMs"))
            assertEquals(actual + 30_000L, windows.getJSONObject(i).getLong("endMs"))
        }
    }
}
