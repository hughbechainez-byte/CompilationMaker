package com.example.compilationmaker

import kotlinx.coroutines.CompletableDeferred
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
}
