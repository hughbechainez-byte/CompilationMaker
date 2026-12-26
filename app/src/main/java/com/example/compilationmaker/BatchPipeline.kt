package com.example.compilationmaker

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

// Keep the original worker count on constrained devices. Only one extra item may
// stay live while its predecessors export, verify or save.
internal fun batchActiveLimit(lanes: Int, pending: Int, lowMemory: Boolean, heapHeadroom: Long): Int {
    require(lanes in 1..2 && lanes <= pending)
    return if (lanes == 2 && pending > 2 && !lowMemory && heapHeadroom >= 32L * 1024 * 1024) 3 else lanes
}

/** One attempt over items without a durable result. No coroutine or buffer per pending video. */
internal class BatchPipeline(
    val scanLanes: Int,
    val activeLimit: Int,
    private val now: () -> Long
) {
    init {
        require(scanLanes in 1..2 && activeLimit in scanLanes..(if (scanLanes == 1) 1 else 3))
    }

    private val start = now()
    private val permits = Semaphore(scanLanes)
    private val outcomes = IntArray(BatchOutcome.values().size)
    private var active = 0
    private var scanning = 0
    private var waiting = 0
    private var peakActive = 0
    private var peakScanning = 0
    private var peakWaiting = 0
    private var exportWaitMs = 0L
    private var scanned = 0
    private var sourceMs = 0L
    private var startedItems = 0
    private var interruptedAfterScan = 0
    private var interruptedSourceMs = 0L
    private var maxExportWaitMs = 0L

    // One export holds the mutex. Sample its cumulative busy time at each scan boundary.
    // This measures overlap with this batch's render stage, not hardware encoder utilization.
    private var renderStart: Long? = null
    private var renderedMs = 0L
    private fun renderTime(at: Long) = renderedMs + (renderStart?.let { at - it } ?: 0L)
    private var scanWorkMs = 0L
    private var overlappedScanWorkMs = 0L

    internal data class ScanTiming(val elapsedMs: Long, val duringRenderMs: Long)

    inner class Slot internal constructor() {
        private var queuedAt: Long? = null
        private var hasScanPermit = true
        var scannedDurationMs: Long = 0L
        private var scanStart: Long? = null
        private var renderedAtStart = 0L

        fun beginScan() = synchronized(this@BatchPipeline) {
            val at = now()
            scanStart = at
            renderedAtStart = renderTime(at)
        }

        fun endScan(): ScanTiming? = synchronized(this@BatchPipeline) {
            val start = scanStart ?: return@synchronized null
            scanStart = null
            val at = now()
            val elapsed = (at - start).coerceAtLeast(0L)
            val overlap = (renderTime(at) - renderedAtStart).coerceIn(0L, elapsed)
            scanWorkMs += elapsed
            overlappedScanWorkMs += overlap
            ScanTiming(elapsed, overlap)
        }

        internal fun beginRender() = synchronized(this@BatchPipeline) {
            renderStart = now()
        }

        internal fun endRender() = synchronized(this@BatchPipeline) {
            renderedMs = renderTime(now())
            renderStart = null
        }

        init {
            synchronized(this@BatchPipeline) {
                startedItems++
                peakActive = maxOf(peakActive, ++active)
                peakScanning = maxOf(peakScanning, ++scanning)
            }
        }

        internal fun queueExport() {
            check(hasScanPermit)
            synchronized(this@BatchPipeline) {
                queuedAt = now()
                peakWaiting = maxOf(peakWaiting, ++waiting)
                scanning--
            }
            hasScanPermit = false
            permits.release()
        }

        internal fun leaveQueue() {
            val queued = queuedAt ?: return
            synchronized(this@BatchPipeline) {
                waiting--
                val wait = (now() - queued).coerceAtLeast(0L)
                exportWaitMs += wait
                maxExportWaitMs = maxOf(maxExportWaitMs, wait)
            }
            queuedAt = null
        }

        internal fun finish(outcome: BatchOutcome?) {
            endScan() // Include partial timing if the scanner threw or was cancelled.
            leaveQueue()
            synchronized(this@BatchPipeline) {
                active--
                if (hasScanPermit) scanning--
                if (outcome != null) {
                    outcomes[outcome.ordinal]++
                    if (scannedDurationMs > 0) {
                        scanned++
                        sourceMs += scannedDurationMs
                    }
                } else if (scannedDurationMs > 0L) {
                    // Still pending on resume. Exclude this work from completed throughput.
                    interruptedAfterScan++
                    interruptedSourceMs += scannedDurationMs
                }
            }
            // Includes no-match, recovery, preflight errors and cancelled scans.
            if (hasScanPermit) permits.release()
        }
    }

    suspend fun <T> process(pending: List<T>, task: suspend (T, Slot) -> BatchOutcome) = coroutineScope {
        val cursor = AtomicInteger()
        List(minOf(activeLimit, pending.size)) {
            async {
                while (cursor.get() < pending.size) {
                    ensureActive()
                    permits.acquire()
                    val index = cursor.getAndIncrement()
                    if (index >= pending.size) {
                        permits.release()
                        break
                    }
                    val slot = Slot()
                    var outcome: BatchOutcome? = null
                    try {
                        ensureActive()
                        outcome = task(pending[index], slot)
                    } finally {
                        slot.finish(outcome)
                    }
                }
            }
        }.awaitAll()
        Unit
    }

    // Read only after all children have exited, including on cancellation.
    fun summary(batchId: String, total: Int, pending: Int, attempt: Int, status: String): JSONObject {
        val wall = (now() - start).coerceAtLeast(0L)
        val finished = outcomes.sum()
        val saved = outcomes[BatchOutcome.SAVED.ordinal]
        return JSONObject().put("recordType", "batch_summary").put("batchBenchmarkSchema", 1)
            .put("batchId", batchId).put("runAttemptCount", attempt).put("status", status)
            .put("totalItems", total).put("previouslyFinished", total - pending).put("pendingAtStart", pending)
            .put("finishedThisAttempt", finished).put("saved", saved)
            .put("noMatches", outcomes[BatchOutcome.NO_MATCHES.ordinal])
            .put("failed", outcomes[BatchOutcome.FAILED.ordinal])
            .put("cancelled", outcomes[BatchOutcome.CANCELLED.ordinal]).put("unfinished", pending - finished)
            .put("startedThisAttempt", startedItems).put("notStarted", pending - startedItems)
            .put("interruptedItems", startedItems - finished)
            .put("interruptedAfterScan", interruptedAfterScan)
            .put("interruptedScannedSourceMs", interruptedSourceMs)
            .put("sumScanWorkMs", scanWorkMs).put("sumScanDuringRenderMs", overlappedScanWorkMs)
            .put("renderBusyMs", renderedMs).put("maxExportWaitMs", maxExportWaitMs)
            .put("scanLanes", scanLanes).put("activeLimit", activeLimit)
            .put("peakActiveItems", peakActive).put("peakScanSlots", peakScanning)
            .put("peakExportRequestsWaiting", peakWaiting).put("sumExportWaitMs", exportWaitMs)
            .put("batchWallMs", wall).put("scannedItemsWithDuration", scanned)
            .put("processedSourceDurationMs", sourceMs).apply {
                if (wall > 0L) {
                    put("finishedItemsPerMinute", finished * 60_000.0 / wall)
                    put("savedItemsPerMinute", saved * 60_000.0 / wall)
                    if (scanned > 0) put("batchThroughput", sourceMs.toDouble() / wall)
                }
            }
    }
}

internal suspend fun <T> Mutex.withBatchExport(slot: BatchPipeline.Slot?, render: suspend () -> T): T {
    // The scanner and its frame buffers have already been closed. Only its plan
    // and job state remain while the next scan takes this permit.
    slot?.queueExport()
    return withLock {
        slot?.leaveQueue()
        currentCoroutineContext().ensureActive()
        slot?.beginRender()
        try {
            render()
        } finally {
            slot?.endRender()
        }
    }
}
