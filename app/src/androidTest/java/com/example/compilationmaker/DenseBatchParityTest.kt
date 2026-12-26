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

/** Disposable emulator only, with automatic saving off. Use -e denseBatch true, optionally
 * -e denseProfile FAST_REUSE -e denseLanes 1 -e denseItems 8 -e denseTrials 3 -e denseMode hybrid.
 * Each run gets a separate trace and fresh file URIs so cached scans cannot inflate throughput. */
@RunWith(AndroidJUnit4::class)
class DenseBatchParityTest {
    @Test fun sustainedFastBatch() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("denseBatch") == "true")
        val profile = args.getString("denseProfile") ?: "FAST"
        require(profile == "FAST" || profile == "FAST_REUSE")
        val lanes = (args.getString("denseLanes") ?: "2").toInt().also { require(it in 1..2) }
        val count = (args.getString("denseItems") ?: "4").toInt().also { require(it in 1..11) }
        val trials = (args.getString("denseTrials") ?: "1").toInt().also { require(it in 1..5) }
        val hybrid = args.getString("denseMode") == "hybrid"
        val rates = List(count) { if (it % 2 == 0) 30 else 60 }
        repeat(trials) { trial -> runTrial(profile, lanes, rates, trial, hybrid) }
    }

    private fun runTrial(profile: String, lanes: Int, rates: List<Int>, trial: Int, hybrid: Boolean) {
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
        val plan = BatchPlan(id, items, ScanWindow(0f, .8f, .1f, .2f).toAreaJson(), profile,
            ExportQuality.Low.ordinal, ExportFormat.Mp4.ordinal, TransitionStyle.Instant.ordinal,
            continuous = true, parallelism = lanes, indexedRefinement = true, fastExport = !hybrid, hybridExport = hybrid)
        val queue = BatchQueue(context)
        val manager = WorkManager.getInstance(context)
        val prefs = context.getSharedPreferences("batch_queue", Context.MODE_PRIVATE)
        val scans = File(context.filesDir, "scan_reports")
        val existing = scans.list().orEmpty().toSet()
        val run = JSONObject().put("batchId", id).put("versionCode", version).put("workerId", plan.workerId.toString())
        run.put("profile", profile).put("scanLanes", plan.laneCount).put("trial", trial)
            .put("hybrid", hybrid).put("count", rates.size)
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
                while (SystemClock.elapsedRealtime() - start < 225_000L * maxOf(4, rates.size)) {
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
                verifyJob(job, report, item, rates[i], plan)
                duration += report.getLong("videoDurationMs")
            }
            val wall = run.getLong("enqueueToTerminalMs")
            run.put("processedSourceDurationMs", duration).put("enqueueToTerminalThroughput", duration.toDouble() / wall)
            if (version >= 95 || summary != null) {
                checkNotNull(summary) { "Missing .89 batch summary" }
                assertEquals("batch_summary", summary.getString("recordType"))
                assertEquals(id, summary.getString("batchId"))
                assertEquals("completed", summary.getString("status"))
                assertEquals(plan.laneCount, summary.getInt("scanLanes"))
                val minimum = if (summary.optInt("admissionRestrictions") > 0) 1 else plan.laneCount
                assertTrue(summary.getInt("peakScanSlots") in minimum..plan.laneCount)
                assertTrue(summary.getInt("peakActiveItems") in minimum..summary.getInt("activeLimit"))
                val upperBound = if (plan.laneCount == 1) 1 else minOf(3, items.size)
                assertTrue(summary.getInt("activeLimit") in plan.laneCount..upperBound)
                if (version >= 100) {
                    assertEquals(0, summary.getInt("reusedScanItems"))
                    assertEquals(0, summary.getInt("interruptedItems"))
                    assertEquals(0, summary.getInt("notStarted"))
                    assertEquals(items.size, summary.getInt("exportWaitSamples"))
                    assertTrue(summary.getLong("p50ExportWaitMs") <= summary.getLong("p95ExportWaitMs"))
                    assertTrue(summary.getLong("p95ExportWaitMs") <= summary.getLong("maxExportWaitMs"))
                    assertTrue(summary.getLong("sumScanDuringRenderMs") in 0L..summary.getLong("sumScanWorkMs"))
                    assertEquals(jobs.sumOf { it!!.getLong("batchScanWorkMs") }, summary.getLong("sumScanWorkMs"))
                }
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

    private fun verifyJob(job: JSONObject, report: JSONObject, item: BatchItem, fps: Int, plan: BatchPlan) {
        assertEquals(plan.id, job.getString("batchId"))
        assertEquals(item.id.toString(), job.getString("jobId"))
        assertEquals(plan.profile, job.getString("profile"))
        assertEquals(30_000L, job.getLong("checkpointIntervalMs"))
        if (plan.laneCount > 1) assertEquals(1, job.getInt("refinementLaneLimit"))
        assertTrue(job.getBoolean("indexedRefinement"))
        assertEquals(plan.fastExport, job.getBoolean("fastExportRequested"))
        assertEquals(plan.hybridExport, job.getBoolean("hybridExportRequested"))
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
