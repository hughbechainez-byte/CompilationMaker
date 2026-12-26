package com.example.compilationmaker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class BatchPipelineTest {
    @Test fun overlapRequiresParallelWorkAndMemoryHeadroom() {
        val enough = 32L * 1024 * 1024
        assertEquals(3, batchActiveLimit(2, 4, false, enough))
        assertEquals(2, batchActiveLimit(2, 2, false, enough))
        assertEquals(2, batchActiveLimit(2, 4, true, enough))
        assertEquals(2, batchActiveLimit(2, 4, false, enough - 1))
        assertEquals(1, batchActiveLimit(1, 4, false, enough))
    }

    @Test fun scansAheadWhileSecondItemWaitsForTheOnlyEncoder() = runBlocking {
        withTimeout(5_000) {
            var clock = 0L
            val pipeline = BatchPipeline(2, 3) { clock }
            val encoder = Mutex()
            val entered = mutableListOf<Int>()
            val rendered = mutableListOf<Int>()
            val startExport = CompletableDeferred<Unit>()
            val encoderBusy = CompletableDeferred<Unit>()
            val thirdStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val work = async {
                pipeline.process((0..11).toList()) { i, slot ->
                    entered += i
                    if (i < 2) startExport.await()
                    if (i == 1) encoderBusy.await()
                    if (i == 2) thirdStarted.complete(Unit)
                    slot.scannedDurationMs = 10_000
                    encoder.withBatchExport(slot) {
                        rendered += i
                        if (i == 0) {
                            encoderBusy.complete(Unit)
                            release.await()
                        }
                        yield()
                    }
                    BatchOutcome.SAVED
                }
            }
            while (entered.size < 2) yield()
            yield()
            assertEquals(listOf(0, 1), entered)
            startExport.complete(Unit)
            thirdStarted.await()
            yield()
            assertEquals(listOf(0, 1, 2), entered)
            assertEquals(listOf(0), rendered)
            clock = 1_000
            release.complete(Unit)
            work.await()
            assertEquals((0..11).toList(), entered)
            assertEquals((0..11).toList(), rendered.sorted())
            val report = pipeline.summary("batch", 12, 12, 0, "completed")
            assertEquals(3, report.getInt("peakActiveItems"))
            assertEquals(2, report.getInt("peakScanSlots"))
            // A newly released encoder can have a granted waiter still awaiting dispatch.
            assertTrue(report.getInt("peakExportRequestsWaiting") in 2..3)
            assertEquals(2_000L, report.getLong("sumExportWaitMs"))
            assertEquals(12, report.getInt("exportWaitSamples"))
            assertEquals(0L, report.getLong("p50ExportWaitMs"))
            assertEquals(1_000L, report.getLong("p95ExportWaitMs"))
            assertEquals(120.0, report.getDouble("batchThroughput"), 0.0)
        }
    }

    @Test fun cancellationDoesNotDrainThePendingQueueOrCommitCancelledItems() = runBlocking {
        withTimeout(5_000) {
            val pipeline = BatchPipeline(2, 3) { 0L }
            val encoder = Mutex()
            val entered = mutableListOf<Int>()
            val blocked = CompletableDeferred<Unit>()
            val work = async {
                pipeline.process((0..9).toList()) { i, slot ->
                    entered += i
                    if (i == 2) {
                        blocked.complete(Unit)
                        awaitCancellation()
                    }
                    slot.scannedDurationMs = 30_000
                    encoder.withBatchExport(slot) { awaitCancellation() }
                }
            }
            blocked.await()
            work.cancelAndJoin()
            assertTrue(work.isCancelled)
            assertFalse(encoder.isLocked)
            assertEquals(listOf(0, 1, 2), entered)
            val report = pipeline.summary("batch", 10, 10, 0, "cancelled")
            assertEquals(0, report.getInt("finishedThisAttempt"))
            assertEquals(10, report.getInt("unfinished"))
            assertEquals(3, report.getInt("startedThisAttempt"))
            assertEquals(7, report.getInt("notStarted"))
            assertEquals(3, report.getInt("interruptedItems"))
            assertEquals(2, report.getInt("interruptedAfterScan"))
            assertEquals(60_000L, report.getLong("interruptedScannedSourceMs"))
            assertEquals(0L, report.getLong("processedSourceDurationMs"))
            assertFalse(report.has("batchThroughput"))
            assertFalse(report.has("finishedItemsPerMinute"))
        }
    }

    @Test fun overlappingScansOnlyChargeTimeInsideTheRenderMutex() = runBlocking {
        withTimeout(5_000) {
            var clock = 0L
            val pipeline = BatchPipeline(2, 3) { clock }
            val encoder = Mutex()
            val scanning = CompletableDeferred<Unit>()
            val rendering = CompletableDeferred<Unit>()
            val measured = CompletableDeferred<Unit>()
            pipeline.process(listOf(0, 1)) { index, slot ->
                if (index == 0) {
                    scanning.await()
                    clock = 100L
                    encoder.withBatchExport(slot) {
                        rendering.complete(Unit)
                        measured.await()
                        clock = 500L
                    }
                } else {
                    slot.beginScan()
                    scanning.complete(Unit)
                    rendering.await()
                    clock = 300L
                    assertEquals(BatchPipeline.ScanTiming(300L, 200L), slot.endScan())
                    assertEquals(null, slot.endScan())
                    measured.complete(Unit)
                    encoder.withBatchExport(slot) { clock = 600L }
                }
                BatchOutcome.SAVED
            }
            val summary = pipeline.summary("overlap", 2, 2, 0, "completed")
            assertEquals(500L, summary.getLong("renderBusyMs"))
            assertEquals(300L, summary.getLong("sumScanWorkMs"))
            assertEquals(200L, summary.getLong("sumScanDuringRenderMs"))
            assertEquals(200L, summary.getLong("maxExportWaitMs"))
            assertEquals(0, summary.getInt("interruptedItems"))
        }
    }

    @Test fun sequentialReplaySkipsPriorWorkAndCountsOnlyScannedMediaInTheRate() = runBlocking {
        withTimeout(5_000) {
            var clock = 120L
            val pipeline = BatchPipeline(1, 1) { clock }
            val encoder = Mutex()
            val order = mutableListOf<String>()
            val pending = listOf("invalid", "empty", "recovered", "new")
            pipeline.process(pending) { name, slot ->
                order += "start-$name"
                yield()
                val outcome = when (name) {
                    "invalid" -> BatchOutcome.FAILED
                    "empty" -> {
                        slot.scannedDurationMs = 60_000
                        BatchOutcome.NO_MATCHES
                    }
                    "recovered" -> BatchOutcome.SAVED
                    else -> {
                        slot.scannedDurationMs = 120_000
                        encoder.withBatchExport(slot) { yield() }
                        BatchOutcome.SAVED
                    }
                }
                order += "end-$name"
                clock += 15_000
                outcome
            }
            assertEquals(pending.flatMap { listOf("start-$it", "end-$it") }, order)
            val report = pipeline.summary("batch", 7, 4, 2, "completed")
            assertEquals("batch_summary", report.getString("recordType"))
            assertFalse(report.has("jobId"))
            assertFalse(report.has("benchmarkSchema"))
            assertEquals(3, report.getInt("previouslyFinished"))
            assertEquals(1, report.getInt("peakActiveItems"))
            assertEquals(1, report.getInt("failed"))
            assertEquals(1, report.getInt("noMatches"))
            assertEquals(2, report.getInt("saved"))
            assertEquals(60_000L, report.getLong("batchWallMs"))
            assertEquals(180_000L, report.getLong("processedSourceDurationMs"))
            assertEquals(3.0, report.getDouble("batchThroughput"), 0.0)
            assertEquals(4.0, report.getDouble("finishedItemsPerMinute"), 0.0)
            assertEquals(2.0, report.getDouble("savedItemsPerMinute"), 0.0)
        }
    }

    private val normal = BatchResources(false, 96L * 1024 * 1024, 0)

    @Test fun pressureRequiresDistinctSamplesAndRecoveryNeedsHeadroomAndCooldown() {
        val policy = BatchAdmission()
        val warm = normal.copy(thermalStatus = 2)
        policy.observe(0, warm, false)
        policy.observe(1_999, warm, false)
        assertEquals(BatchAdmission.Mode.NORMAL, policy.mode)
        policy.observe(2_000, warm, false)
        assertEquals(BatchAdmission.Mode.ONE_SCAN, policy.mode)
        assertTrue(policy.allows(active = 1, scanning = 0))
        assertFalse(policy.allows(active = 1, scanning = 1))
        assertFalse(policy.allows(active = 2, scanning = 0))
        policy.observe(4_000, normal.copy(thermalStatus = 3), false)
        assertEquals(BatchAdmission.Mode.SERIAL, policy.mode)
        assertTrue(policy.allows(active = 0, scanning = 0))
        assertFalse(policy.allows(active = 1, scanning = 0))
        policy.observe(6_000, normal, false)
        policy.observe(8_000, normal, false)
        assertEquals(BatchAdmission.Mode.SERIAL, policy.mode)
        policy.observe(10_000, normal.copy(heapHeadroomBytes = 36L * 1024 * 1024), false)
        policy.observe(12_000, null, false)
        policy.observe(14_000, normal, false)
        assertEquals(BatchAdmission.Mode.SERIAL, policy.mode)
        policy.observe(16_000, normal, false)
        assertEquals(BatchAdmission.Mode.NORMAL, policy.mode)
        assertEquals(2, policy.restrictions)
        assertEquals(1, policy.restorations)
        assertEquals(3, policy.thermalPressureSamples)
        policy.observe(18_000, normal, true)
        assertEquals(BatchAdmission.Mode.ONE_SCAN, policy.mode)
        policy.observe(20_000, normal.copy(heapHeadroomBytes = 31L * 1024 * 1024), false)
        assertEquals(BatchAdmission.Mode.SERIAL, policy.mode)
        assertEquals(1, policy.memoryPressureSamples)
    }

    @Test fun pressureOnlyDefersNewJobsAndDoesNotBlockTheExportMutex() = runBlocking {
        withTimeout(5_000) {
            var time = 0L
            var resources = normal
            val pipeline = BatchPipeline(2, 3, { resources }) { time }
            val encoder = Mutex()
            val bothStarted = CompletableDeferred<Unit>()
            val queued = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = mutableListOf<Int>()
            val saved = mutableListOf<Int>()
            val work = async {
                pipeline.process((0..7).toList()) { i, slot ->
                    entered += i
                    if (i == 0) {
                        bothStarted.await()
                        time = 3_000
                        resources = normal.copy(lowMemory = true)
                    } else if (i == 1) {
                        bothStarted.complete(Unit)
                        queued.await()
                    }
                    encoder.withBatchExport(slot) {
                        if (i == 0) {
                            queued.complete(Unit)
                            release.await()
                        }
                        saved += i
                        time += 3_000
                        yield()
                    }
                    BatchOutcome.SAVED
                }
            }
            queued.await()
            repeat(4) { yield() }
            assertEquals(listOf(0, 1), entered)
            release.complete(Unit)
            work.await()
            assertEquals((0..7).toList(), entered)
            assertEquals(entered, saved)
            assertFalse(encoder.isLocked)
            val summary = pipeline.summary("hot", 8, 8, 0, "completed")
            assertEquals(2, summary.getInt("peakActiveItems"))
            assertTrue(summary.getInt("delayedAdmissions") > 0)
            assertEquals("SERIAL", summary.getString("admissionModeAtEnd"))
            assertEquals(0, summary.getInt("unfinished"))
            assertEquals(8, summary.getInt("saved"))
        }
    }

    @Test fun cancellationDuringPressureWaitHonorsDurableResultsAndNeverClaimsAnotherJob() = runBlocking {
        withTimeout(5_000) {
            var time = 200L
            val pipeline = BatchPipeline(2, 3, { normal.copy(thermalStatus = 4) }) { time }
            val committed = CompletableDeferred<Unit>()
            val work = async {
                pipeline.process((0..10).toList()) { index, slot ->
                    assertEquals(0, index)
                    slot.scannedDurationMs = 10_000L
                    slot.committed(BatchOutcome.SAVED)
                    committed.complete(Unit)
                    awaitCancellation()
                }
            }
            committed.await()
            yield()
            time += 100
            work.cancelAndJoin()
            val report = pipeline.summary("stop", 11, 11, 0, "cancelled")
            assertEquals(1, report.getInt("startedThisAttempt"))
            assertEquals(1, report.getInt("finishedThisAttempt"))
            assertEquals(1, report.getInt("saved"))
            assertEquals(10, report.getInt("notStarted"))
            assertEquals(0, report.getInt("interruptedItems"))
            assertEquals(4, report.getInt("peakThermalStatus"))
            assertEquals(1, report.getInt("delayedAdmissions"))
            assertEquals(100L, report.getLong("admissionWaitMs"))
        }
    }

    @Test fun reusedScansHaveSeparateTimeAndCannotInflateFreshThroughput() = runBlocking {
        var clock = 0L
        val pipeline = BatchPipeline(1, 1) { clock }
        pipeline.process(listOf(false, true)) { reused, slot ->
            slot.beginScan()
            clock += if (reused) 100L else 900L
            slot.reusedScan = reused
            slot.endScan()
            slot.scannedDurationMs = if (reused) 30_000L else 10_000L
            BatchOutcome.SAVED
        }
        val summary = pipeline.summary("cached", 2, 2, 0, "completed")
        assertEquals(900L, summary.getLong("sumScanWorkMs"))
        assertEquals(100L, summary.getLong("reusedScanWorkMs"))
        assertEquals(10_000L, summary.getLong("processedSourceDurationMs"))
        assertEquals(30_000L, summary.getLong("reusedScanSourceMs"))
        assertEquals(1, summary.getInt("reusedScanItems"))
        assertEquals(40.0, summary.getDouble("inclusiveBatchThroughput"), 0.0)
        assertFalse(summary.has("batchThroughput"))
    }

    @Test fun freshScanWithReusedOutputIsExcludedFromFreshBatchRate() = runBlocking {
        var clock = 0L
        val pipeline = BatchPipeline(1, 1) { clock }
        pipeline.process(listOf(false, true)) { reuseOutput, slot ->
            slot.beginScan()
            clock += 1_000L
            slot.endScan()
            slot.scannedDurationMs = 30_000L
            slot.reusedOutput = reuseOutput
            BatchOutcome.SAVED
        }
        val summary = pipeline.summary("cached", 2, 2, 0, "completed")
        assertEquals(0, summary.getInt("reusedScanItems"))
        assertEquals(1, summary.getInt("reusedOutputItems"))
        assertEquals(30.0, summary.getDouble("inclusiveBatchThroughput"), 0.0)
        assertFalse(summary.has("batchThroughput"))
    }

    @Test fun twoSlowFreshScansTriggerTemporaryOcrBackoffAndSeparatePerJobPeaks() = runBlocking {
        var time = 0L
        val pipeline = BatchPipeline(2, 3, { normal }) { time }
        pipeline.process((0..3).toList()) { item, slot ->
            slot.reusedScan = item == 1
            slot.recordDiagnostics(JSONObject().put("peakActiveOcrRequests", if (item == 1) 7 else 2)
                .put("codecDecoderStarts", 3L).put("ocrRawSamples", 10).put("ocrRawP95Ms", 510L))
            time += 3_000L
            BatchOutcome.NO_MATCHES
        }
        val summary = pipeline.summary("slow", 4, 4, 0, "completed")
        assertEquals(2, summary.getInt("peakActiveOcrRequestsPerJob"))
        assertEquals(9L, summary.getLong("codecDecoderStarts"))
        assertEquals(3, summary.getInt("slowOcrScans"))
        assertEquals(1, summary.getInt("admissionRestrictions"))
        assertEquals("ONE_SCAN", summary.getString("admissionModeAtEnd"))
    }

    @Test fun concurrentAdmissionsStayBoundedAndClaimEveryItemOnceAcrossPressureChanges() = runBlocking {
        withTimeout(10_000L) {
            val time = AtomicLong()
            val pipeline = BatchPipeline(2, 3, {
                normal.copy(lowMemory = time.get() / 24_000L % 2 == 1L)
            }) { time.get() }
            val encoder = Mutex()
            val seen = ConcurrentHashMap.newKeySet<Int>()
            val items = (0 until 256).toList()
            async(Dispatchers.Default) {
                pipeline.process(items) { index, slot ->
                    assertTrue(seen.add(index))
                    time.addAndGet(2_000L)
                    yield()
                    if (index % 4 != 0) {
                        encoder.withBatchExport(slot) { yield() }
                        BatchOutcome.SAVED
                    } else BatchOutcome.NO_MATCHES
                }
            }.await()
            assertEquals(items.toSet(), seen)
            assertFalse(encoder.isLocked)
            val summary = pipeline.summary("concurrent", items.size, items.size, 0, "completed")
            assertTrue(summary.getInt("peakScanSlots") in 1..2)
            assertTrue(summary.getInt("peakActiveItems") in 1..3)
            assertTrue(summary.getInt("admissionRestrictions") > 0)
            assertEquals(192, summary.getInt("saved"))
            assertEquals(64, summary.getInt("noMatches"))
            assertEquals(0, summary.getInt("unfinished"))
        }
    }

    @Test fun missingPressureDataRetainsCapacityButNeverSwallowsCancellation() = runBlocking {
        val unavailable = BatchPipeline(2, 3, { error("service missing") }) { 10L }
        unavailable.process((1..10).toList()) { _, _ -> yield(); BatchOutcome.SAVED }
        val summary = unavailable.summary("normal", 10, 10, 0, "completed")
        assertEquals(2, summary.getInt("peakScanSlots"))
        assertEquals(10, summary.getInt("saved"))
        assertEquals(0, summary.getInt("admissionRestrictions"))
        val cancelled = BatchPipeline(2, 3, { throw CancellationException("stop") }) { 0L }
        val failure = runCatching {
            cancelled.process(listOf(1, 2)) { _, _ -> error("no work may be started") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, cancelled.summary("cancelled", 2, 2, 0, "cancelled").getInt("startedThisAttempt"))
    }
}
