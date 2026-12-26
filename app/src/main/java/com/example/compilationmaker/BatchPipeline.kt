package com.example.compilationmaker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

// Keep the original worker count on constrained devices. Only one extra item may
// stay live while its predecessors export, verify or save.
internal fun batchActiveLimit(lanes: Int, pending: Int, lowMemory: Boolean, heapHeadroom: Long): Int {
    require(lanes in 1..2 && lanes <= pending)
    return if (lanes == 2 && pending > 2 && !lowMemory && heapHeadroom >= 32L * 1024 * 1024) 3 else lanes
}

internal data class BatchResources(val lowMemory: Boolean, val heapHeadroomBytes: Long, val thermalStatus: Int?)

/** Changes only admission of future jobs. No running decoder or renderer is stopped. */
internal class BatchAdmission {
    enum class Mode { NORMAL, ONE_SCAN, SERIAL }
    var mode = Mode.NORMAL
        private set
    var restrictions = 0
        private set
    var restorations = 0
        private set
    var minHeapHeadroomBytes: Long? = null
        private set
    var peakThermalStatus: Int? = null
        private set
    var memoryPressureSamples = 0
        private set
    var thermalPressureSamples = 0
        private set
    var backlogSamples = 0
        private set
    var samples = 0
        private set
    private var warmSamples = 0
    private var healthySamples = 0
    private var lastPressureMs = 0L
    private var lastSampleMs: Long? = null

    // Parallel admissions in the same burst must not look like sustained pressure or recovery.
    fun needsSample(at: Long) = lastSampleMs?.let { at - it >= SAMPLE_MS } ?: true

    fun observe(at: Long, sample: BatchResources?, sustainedBacklog: Boolean, slowOcr: Boolean = false) {
        if (!needsSample(at)) return
        lastSampleMs = at
        samples++
        sample?.let {
            minHeapHeadroomBytes = minOf(minHeapHeadroomBytes ?: Long.MAX_VALUE, it.heapHeadroomBytes)
            it.thermalStatus?.let { level -> peakThermalStatus = maxOf(peakThermalStatus ?: 0, level) }
        }
        val thermal = sample?.thermalStatus ?: 0
        val memory = sample != null && (sample.lowMemory || sample.heapHeadroomBytes < 32L * MIB)
        if (memory) memoryPressureSamples++
        if (thermal >= 2) thermalPressureSamples++
        if (sustainedBacklog) backlogSamples++
        warmSamples = if (thermal >= 2) warmSamples + 1 else 0
        // Android reports MODERATE as 2 and SEVERE as 3. Keep existing work draining
        // during an emergency, then allow a single new item even if pressure persists.
        val next = when {
            memory || thermal >= 3 -> Mode.SERIAL
            warmSamples >= 2 || sustainedBacklog || slowOcr -> Mode.ONE_SCAN
            else -> Mode.NORMAL
        }
        if (next != Mode.NORMAL) {
            healthySamples = 0
            lastPressureMs = at
            if (next.ordinal > mode.ordinal) {
                restrictions++
                mode = next
            }
        } else if (mode != Mode.NORMAL) {
            val healthy = sample != null && sample.heapHeadroomBytes >= 48L * MIB && thermal < 2
            healthySamples = if (healthy) healthySamples + 1 else 0
            if (healthySamples >= 2 && at - lastPressureMs >= COOLDOWN_MS) {
                restorations++
                mode = Mode.NORMAL
                healthySamples = 0
            }
        }
    }

    fun allows(active: Int, scanning: Int): Boolean = when (mode) {
        Mode.NORMAL -> true
        Mode.ONE_SCAN -> scanning == 0 && active < 2
        Mode.SERIAL -> active == 0
    }

    companion object {
        private const val MIB = 1024L * 1024L
        const val SAMPLE_MS = 2_000L
        private const val COOLDOWN_MS = 10_000L
    }
}

/** One attempt over items without a durable result. No coroutine or buffer per pending video. */
internal class BatchPipeline(
    val scanLanes: Int,
    val activeLimit: Int,
    private val sampleResources: (() -> BatchResources)? = null,
    private val now: () -> Long
) {
    init {
        require(scanLanes in 1..2 && activeLimit in scanLanes..(if (scanLanes == 1) 1 else 3))
    }

    private val start = now()
    private val admission = BatchAdmission()
    private val changed = MutableStateFlow(0L)
    private var delayedAdmissions = 0
    private var admissionWaitMs = 0L
    private val exportWaits = ArrayList<Long>()
    private var reusedOutputItems = 0
    private var reusedScanItems = 0
    private var reusedScanSourceMs = 0L
    private var reusedScanWorkMs = 0L
    private var peakActiveOcrRequestsPerJob = 0
    private var codecDecoderStarts = 0L
    private var slowOcrScans = 0
    private var consecutiveSlowScans = 0
    private var ocrHoldUntil = 0L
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
        var reusedOutput = false
        var reusedScan = false
        private var committed: BatchOutcome? = null

        // Per-job maxima cannot be summed to infer simultaneous requests across jobs.
        fun recordDiagnostics(metrics: JSONObject?) = synchronized(this@BatchPipeline) {
            if (metrics == null || reusedScan) return@synchronized
            peakActiveOcrRequestsPerJob = maxOf(peakActiveOcrRequestsPerJob, metrics.optInt("peakActiveOcrRequests"))
            codecDecoderStarts += metrics.optLong("codecDecoderStarts")
            if (metrics.optInt("ocrRawSamples") < 8) return@synchronized
            if (metrics.optLong("ocrRawP95Ms") >= 500L) {
                slowOcrScans++
                consecutiveSlowScans++
                if (consecutiveSlowScans >= 2) ocrHoldUntil = now() + 15_000L
            } else {
                consecutiveSlowScans = 0
                ocrHoldUntil = 0L
            }
        }

        // Preserve the receipt in this attempt's totals even if notification publication fails.
        fun committed(outcome: BatchOutcome) { committed = outcome }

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
            if (reusedScan) {
                reusedScanWorkMs += elapsed
            } else {
                scanWorkMs += elapsed
                overlappedScanWorkMs += overlap
            }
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
                hasScanPermit = false
                changed.value++
            }
        }

        internal fun leaveQueue() {
            val queued = queuedAt ?: return
            synchronized(this@BatchPipeline) {
                waiting--
                val wait = (now() - queued).coerceAtLeast(0L)
                exportWaits.add(wait)
                exportWaitMs += wait
                maxExportWaitMs = maxOf(maxExportWaitMs, wait)
            }
            queuedAt = null
        }

        internal fun finish(returned: BatchOutcome?) {
            val outcome = committed ?: returned
            endScan() // Include partial timing if the scanner threw or was cancelled.
            leaveQueue()
            synchronized(this@BatchPipeline) {
                active--
                if (hasScanPermit) scanning--
                if (outcome != null) {
                    outcomes[outcome.ordinal]++
                    if (reusedOutput) reusedOutputItems++
                    if (reusedScan) {
                        reusedScanItems++
                        reusedScanSourceMs += scannedDurationMs
                    } else if (scannedDurationMs > 0) {
                        scanned++
                        sourceMs += scannedDurationMs
                    }
                } else if (!reusedScan && scannedDurationMs > 0L) {
                    // Still pending on resume. Exclude this work from completed throughput.
                    interruptedAfterScan++
                    interruptedSourceMs += scannedDurationMs
                }
                changed.value++
            }
        }
    }

    // Only the head of the FIFO admission queue samples pressure. No decoder has been
    // opened or job claimed at this point. A generation change prevents missed wakeups.
    private suspend fun awaitSlot(): Slot {
        var delayedAt: Long? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val generation = changed.value
                val at = now()
                if (sampleResources != null && admission.needsSample(at)) {
                    val sample = try {
                        sampleResources.invoke()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RuntimeException) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                    synchronized(this) {
                        val backlog = waiting > 0 && (exportWaits.lastOrNull() ?: 0L) >= 15_000L &&
                            (renderStart?.let { at - it >= 15_000L } == true ||
                                exportWaits.getOrNull(exportWaits.size - 2)?.let { it >= 15_000L } == true)
                        admission.observe(at, sample, backlog, at < ocrHoldUntil)
                    }
                }
                currentCoroutineContext().ensureActive()
                val pressureBlocked = synchronized(this) {
                    val free = scanning < scanLanes
                    if (free && admission.allows(active, scanning)) return Slot()
                    free
                }
                if (pressureBlocked && delayedAt == null) {
                    delayedAt = now()
                    delayedAdmissions++
                }
                // During a long scan, let a cooled device recover without waiting for a
                // stage change. Full capacity needs no polling. Cancellation leaves no permit.
                if (pressureBlocked) {
                    withTimeoutOrNull(BatchAdmission.SAMPLE_MS) { changed.first { it != generation } }
                } else {
                    changed.first { it != generation }
                }
            }
        } finally {
            delayedAt?.let { admissionWaitMs += (now() - it).coerceAtLeast(0L) }
        }
    }

    suspend fun <T> process(pending: List<T>, task: suspend (T, Slot) -> BatchOutcome) = coroutineScope {
        var cursor = 0
        val gate = Mutex()
        List(minOf(activeLimit, pending.size)) {
            async {
                while (true) {
                    val (index, slot) = gate.withLock {
                        if (cursor >= pending.size) return@async
                        val next = awaitSlot()
                        cursor++ to next
                    }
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
        val sorted = exportWaits.sorted()
        fun percentile(percent: Int) = if (sorted.isEmpty()) 0L else
            sorted[((sorted.size.toLong() * percent + 99) / 100).toInt() - 1]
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
            .put("exportWaitSamples", sorted.size)
            .put("p50ExportWaitMs", percentile(50)).put("p95ExportWaitMs", percentile(95))
            .put("admissionSamples", admission.samples).put("admissionModeAtEnd", admission.mode.name)
            .put("admissionRestrictions", admission.restrictions).put("admissionRestorations", admission.restorations)
            .put("delayedAdmissions", delayedAdmissions).put("admissionWaitMs", admissionWaitMs)
            .put("minHeapHeadroomBytes", admission.minHeapHeadroomBytes ?: JSONObject.NULL)
            .put("peakThermalStatus", admission.peakThermalStatus ?: JSONObject.NULL)
            .put("memoryPressureSamples", admission.memoryPressureSamples)
            .put("thermalPressureSamples", admission.thermalPressureSamples)
            .put("renderBacklogSamples", admission.backlogSamples)
            .put("peakActiveOcrRequestsPerJob", peakActiveOcrRequestsPerJob)
            .put("codecDecoderStarts", codecDecoderStarts).put("slowOcrScans", slowOcrScans)
            .put("reusedOutputItems", reusedOutputItems)
            .put("reusedScanItems", reusedScanItems).put("reusedScanSourceMs", reusedScanSourceMs)
            .put("reusedScanWorkMs", reusedScanWorkMs)
            .put("scanLanes", scanLanes).put("activeLimit", activeLimit)
            .put("peakActiveItems", peakActive).put("peakScanSlots", peakScanning)
            .put("peakExportRequestsWaiting", peakWaiting).put("sumExportWaitMs", exportWaitMs)
            .put("batchWallMs", wall).put("scannedItemsWithDuration", scanned)
            .put("processedSourceDurationMs", sourceMs).apply {
                if (wall > 0L) {
                    put("finishedItemsPerMinute", finished * 60_000.0 / wall)
                    put("savedItemsPerMinute", saved * 60_000.0 / wall)
                    if (scanned > 0 && reusedScanItems == 0 && reusedOutputItems == 0) put("batchThroughput", sourceMs.toDouble() / wall)
                    if (scanned + reusedScanItems > 0) {
                        put("inclusiveBatchThroughput", (sourceMs + reusedScanSourceMs).toDouble() / wall)
                    }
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
