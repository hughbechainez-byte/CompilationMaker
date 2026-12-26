package com.example.compilationmaker

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.system.Os
import androidx.core.app.NotificationCompat
import androidx.work.Data
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hughbechainez.numberchangedetector.scanner.ScanSourceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class CompilationWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private class VideoProgress(val item: BatchItem? = null) {
        var percent = 0
        var stage = ""
        var lastProgressTime = 0L
        var lastNotificationStage = ""
        var lastNotificationTime = 0L
    }

    private val singleProgress = VideoProgress()
    private val activeProgress = linkedMapOf<UUID, VideoProgress>()
    private var batchTotal = 0
    private var batchFinished = 0
    private val exportMutex = Mutex()
    private val historyStore by lazy { SourceHistoryStore(applicationContext) }

    // All snapshots and progress publication are serialized on this worker.
    private fun liveItems() = activeProgress.values.map {
        LiveBatchItem(requireNotNull(it.item).id,it.percent.coerceIn(0,99),it.stage.ifBlank { "starting" })
    }

    private fun batchOverallPercent() = parallelBatchPercent(batchTotal,batchFinished,liveItems())

    @Synchronized
    private fun beginItem(item: BatchItem): VideoProgress {
        val progress = VideoProgress(item)
        activeProgress[item.id] = progress
        setProgressCompat(progress,"starting","Preparing compilation",0)
        setForegroundCompat(progress,"starting","Preparing compilation",0)
        return progress
    }

    @Synchronized
    private fun completeItem(progress: VideoProgress) {
        activeProgress.remove(requireNotNull(progress.item).id)
        batchFinished++
        publishProgressData(progress,"item_finished","Video finished",100,pipelineState = CompilationPipelineState.SUCCEEDED)
        setForegroundCompat(progress,"item_finished","Video finished",100)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (inputData.getString(BatchQueue.KEY_BATCH_ID) == null) return@withContext compileVideo()
        val queue = BatchQueue(applicationContext)
        if (inputData.getBoolean(BatchQueue.KEY_CONTINUOUS_BATCH, false)) {
            val plan = queue.plan(requireNotNull(inputData.getString(BatchQueue.KEY_BATCH_ID)))
                ?: return@withContext Result.failure(workDataOf(KEY_ERROR_MESSAGE to "Batch plan missing"))
            return@withContext compileBatch(queue, plan)
        }
        if (queue.result(id) != null) return@withContext Result.success()
        val result = compileVideo()
        val data = when (result) {
            is Result.Success -> result.outputData
            is Result.Failure -> result.outputData
            else -> return@withContext result
        }
        queue.finish(id, queue.outcome(data))
        // WorkManager dependencies require scheduler success to start the next video.
        // The per-video outcome, including failure or no matches, is already durable.
        Result.success()
    }

    // One WorkRequest owns the foreground service until every item is terminal.
    // Completed item results are durable, so a rescheduled batch skips them.
    private suspend fun compileBatch(queue: BatchQueue, plan: BatchPlan): Result = withContext(Dispatchers.IO) {
        val pending = plan.items.filter { queue.result(it.id) == null }
        if (pending.isEmpty()) return@withContext Result.success()
        batchTotal = plan.items.size
        batchFinished = batchTotal - pending.size
        promoteToForeground("starting", "Preparing batch", 0)?.let { return@withContext it }
        val lanes = plan.laneCount.coerceAtMost(pending.size)
        val limit = if (lanes == 1 || pending.size <= lanes) lanes else runCatching {
            val manager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memory = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
            val runtime = Runtime.getRuntime()
            val headroom = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            batchActiveLimit(lanes, pending.size, manager.isLowRamDevice || memory.lowMemory, headroom)
        }.getOrDefault(lanes)
        val pipeline = BatchPipeline(lanes, limit, sampleResources = {
            val memory = ActivityManager.MemoryInfo()
            (applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
            val runtime = Runtime.getRuntime()
            val headroom = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
            val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching {
                (applicationContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus
            }.getOrNull() else null
            BatchResources(memory.lowMemory, headroom, thermal)
        }, now = android.os.SystemClock::elapsedRealtime)
        AppLog.i(applicationContext, "CompilationWorker", "[batch] $lanes scan lanes, $limit active items, one export at a time")
        var status = "interrupted"
        try {
            pipeline.process(pending) { item, slot ->
                val progress = beginItem(item)
                val result = try {
                    compileVideo(queue.inputFor(plan, item), alreadyForeground = true, progress = progress,
                        refinementLimit = if (lanes > 1) 1 else null, batchSlot = slot)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    recordHandledWorkerFailure(applicationContext, "CompilationWorker", "Batch item failed", failure)
                    Result.failure(workDataOf(KEY_ERROR_MESSAGE to (failure.message ?: "Compilation failed")))
                }
                val data = when (result) {
                    is Result.Success -> result.outputData
                    is Result.Failure -> result.outputData
                    else -> workDataOf(KEY_ERROR_MESSAGE to "Compilation interrupted; retry this video")
                }
                val outcome = queue.outcome(data)
                queue.finish(item.id, outcome)
                slot.committed(outcome.outcome)
                completeItem(progress)
                outcome.outcome
            }
            status = "completed"
            Result.success()
        } catch (cancelled: CancellationException) {
            status = "cancelled"
            throw cancelled
        } finally {
            // Attempt-level wall time stays separate from job timings and personal history.
            runCatching {
                val summary = pipeline.summary(plan.id, batchTotal, pending.size, runAttemptCount, status)
                    .put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                    .put("finishedAt", System.currentTimeMillis())
                val dir = File(applicationContext.filesDir, "benchmarks").apply { mkdirs() }
                val target = File(dir, "${summary.getLong("finishedAt")}-batch-$id.json")
                val temp = File(dir, ".${target.name}.tmp")
                try {
                    temp.writeText(summary.toString(2))
                    check(temp.renameTo(target))
                } finally {
                    temp.delete()
                }
                AppLog.i(applicationContext, "CompilationWorker", "[batch] $summary")
            }.onFailure { AppLog.w(applicationContext, "CompilationWorker", "Batch timing unavailable", it) }
        }
    }

    private suspend fun compileVideo(settings: Data = inputData, alreadyForeground: Boolean = false,
        progress: VideoProgress = singleProgress, refinementLimit: Int? = null,
        batchSlot: BatchPipeline.Slot? = null): Result = withContext(Dispatchers.IO) {
        val workId = progress.item?.id?.toString() ?: id.toString()
        val jobStore = CompilationJobStore(applicationContext)
        if (!alreadyForeground) promoteToForeground("starting", "Preparing compilation", 0)?.let {
            jobStore.updateState(workId, CompilationPipelineState.FAILED, "foreground", FOREGROUND_PROMOTION_ERROR, 0)
            AppLog.i(applicationContext, "CompilationWorker", "[worker] returning failure: $FOREGROUND_PROMOTION_ERROR thread=${Thread.currentThread().name}")
            return@withContext it
        }

        val sourceUriRaw = settings.getString(KEY_SOURCE_URI)
        val qualityOrdinal = settings.getInt(KEY_QUALITY_ORDINAL, ExportQuality.Medium.ordinal)
        val formatOrdinal = settings.getInt(KEY_FORMAT_ORDINAL, ExportFormat.Mp4.ordinal)
        val transitionOrdinal = settings.getInt(KEY_TRANSITION_STYLE_ORDINAL, TransitionStyle.Instant.ordinal)
        val scanModeOrdinal = settings.getInt(KEY_SCAN_MODE, ScanMode.StableCheckpoint.ordinal)
        val checkpointIntervalMs = settings.getLong(KEY_CHECKPOINT_INTERVAL_MS, 30_000L)
        val scannerProfileId = settings.getString(KEY_SCANNER_PROFILE_ID)
        val fastExport = settings.getBoolean("fastExport",false)
        val hybridExport = settings.getBoolean("hybridExport",false)
        val indexedRefinement = settings.getBoolean("indexedRefinement",false)
        val experimentalTurbo = fastExport || hybridExport || scannerProfileId in setOf("FAST_TURBO_45","HYPER_15","HYPER_10")
        val scanWindowRaw = settings.getString(KEY_SCAN_WINDOW)
        val expectedOutputPath = settings.getString(CompilationJobContract.KEY_EXPECTED_OUTPUT_PATH).orEmpty()
        val expectedOutputFile = expectedOutputPath.takeIf { it.isNotBlank() }?.let(::File)

        if (sourceUriRaw.isNullOrBlank()) {
            val message = "Missing source video"
            jobStore.updateState(workId, CompilationPipelineState.FAILED, "preparing", message, 0)
            AppLog.i(applicationContext, "CompilationWorker", "[worker] returning failure: $message thread=${Thread.currentThread().name}")
            return@withContext Result.failure(workDataOf(
                KEY_ERROR_MESSAGE to message,
                CompilationJobContract.KEY_ERROR_STAGE to "preparing",
                CompilationJobContract.KEY_ERROR_TYPE to "InvalidInput"
            ))
        }

        setProgressCompat(progress, "starting", "Preparing compilation", 0)

        val sourceUri = runCatching { Uri.parse(sourceUriRaw) }.getOrNull()
            ?: run {
                val message = "Invalid source URI"
                jobStore.updateState(workId, CompilationPipelineState.FAILED, "preparing", message, 0)
                AppLog.i(applicationContext, "CompilationWorker", "[worker] returning failure: $message thread=${Thread.currentThread().name}")
                return@withContext Result.failure(workDataOf(
                    KEY_ERROR_MESSAGE to message,
                    CompilationJobContract.KEY_ERROR_STAGE to "preparing",
                    CompilationJobContract.KEY_ERROR_TYPE to "InvalidInput"
                ))
            }

        val quality = ExportQuality.values().getOrNull(qualityOrdinal) ?: ExportQuality.Medium
        val format = ExportFormat.values().getOrNull(formatOrdinal) ?: ExportFormat.Mp4
        val transitionStyle = TransitionStyle.values().getOrNull(transitionOrdinal) ?: TransitionStyle.Instant
        val scanMode = ScanMode.values().getOrNull(scanModeOrdinal) ?: ScanMode.StableCheckpoint
        val scanWindow = parseScanWindow(scanWindowRaw)
        val engine = VideoCompilationEngine(applicationContext)
        val automation = CompletionAutomation(applicationContext)
        val previous = automation.receipt(workId)
        if (previous != null && previous.source == sourceUriRaw &&
            previous.outputPath == expectedOutputPath && automation.validPublicCopy(previous)) {
            val recovered = try { engine.verifyCompilationOutput(File(previous.outputPath)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (recovered != null) {
                val recoveredState = if (previous.confirmed) CompilationPipelineState.SUCCEEDED else CompilationPipelineState.PROVISIONAL_SUCCEEDED
                jobStore.updateState(workId,recoveredState,"completed",automation.describe(previous),100)
                engine.close()
                return@withContext Result.success(workDataOf(
                    KEY_OUTPUT_PATH to recovered.file.absolutePath,
                    CompilationJobContract.KEY_OUTPUT_URI to recovered.uri,
                    CompilationJobContract.KEY_OUTPUT_SIZE_BYTES to recovered.sizeBytes,
                    CompilationJobContract.KEY_OUTPUT_DURATION_MS to recovered.durationMs,
                    CompilationJobContract.KEY_PIPELINE_STATE to recoveredState.name,
                    CompilationJobContract.KEY_PREVIEW_CLASSIFICATION to (if (previous.confirmed) "CONFIRMED" else "PROVISIONAL"),
                    KEY_FORMAT_ORDINAL to format.ordinal,
                    CompletionAutomation.KEY_COMPLETION_STATUS to automation.describe(previous)
                ))
            }
        }
        var fallbackUsed = false
        var failureReason: String? = null
        var outputForCleanup: File? = expectedOutputFile

        val benchmark = PerformanceBenchmark(applicationContext,workId,scannerProfileId.orEmpty(),indexedRefinement,fastExport)
        return@withContext try {
            benchmark.configure(sourceUri,checkpointIntervalMs,hybridExport,quality.name,format.name,transitionStyle.name,scanWindowRaw,alreadyForeground,refinementLimit,settings.getString(BatchQueue.KEY_BATCH_ID))
            ensureActive()
            benchmark.scanStarted()
            batchSlot?.beginScan()
            // A fresh scan is always available through Fast 30s (rescan). Never short-circuit a
            // request that can delete an original, or grant deletion eligibility to a cached job.
            val cacheTicket = if (scannerProfileId == "FAST_REUSE" && scanMode == ScanMode.StableCheckpoint &&
                !automation.options().autoDelete) {
                benchmark.reusePolicy(scanWindow)?.let { VerifiedScanReuse.forMedia(applicationContext, sourceUri, it) }
            } else null
            var scanResult = runScanWithMode(
                workId = workId,
                refinementLimit = refinementLimit,
                sourceUri = sourceUri,
                scanWindow = scanWindow,
                scanIntervalMs = checkpointIntervalMs,
                scannerProfileId = scannerProfileId,
                indexedRefinement = indexedRefinement,
                cacheTicket = cacheTicket
            ) { state, message, percent ->
                val phase = progressPhaseForState(state, scanMode)
                setProgressCompat(progress, phase, message, percent, pipelineState = state)
                setForegroundCompat(progress, phase, message, percent, pipelineState = state)
                if (!isActive) {
                    throw CancellationException("Job cancelled")
                }
            }

            if (scanMode == ScanMode.Experimental && !scanResult.success) {
                fallbackUsed = true
                failureReason = scanResult.failureReason
                setProgressCompat(progress, "fallback", "Experimental mode failed, falling back to stable checkpoint", 50, true)
                setForegroundCompat(progress, "fallback", "Experimental mode failed, falling back to stable checkpoint", 50, true)
                scanResult = runScanWithMode(
                workId = workId,
                refinementLimit = refinementLimit,
                    sourceUri = sourceUri,
                    scanWindow = scanWindow,
                    scanIntervalMs = 30_000L,
                    scannerProfileId = "FAST"
                ) { state, message, percent ->
                    val phase = progressPhaseForState(state, ScanMode.StableCheckpoint)
                    setProgressCompat(progress, phase, message, percent, pipelineState = state)
                    setForegroundCompat(progress, phase, message, percent, pipelineState = state)
                    if (!isActive) throw CancellationException("Job cancelled")
                }
            }

            val reusedScan = cacheTicket?.used == true
            batchSlot?.reusedScan = reusedScan
            benchmark.scanCache(cacheTicket)
            benchmark.scanFinished(scanResult.reportPath, batchSlot?.endScan())
            batchSlot?.recordDiagnostics(benchmark.scannerDiagnostics())
            if (!scanResult.success) {
                throw scanResult.failure ?: IllegalStateException(scanResult.failureReason ?: "Scan failed")
            }
            batchSlot?.scannedDurationMs = scanResult.durationMs

            if (scanResult.strategyFallbackUsed) {
                fallbackUsed = true
                failureReason = listOfNotNull(
                    failureReason?.takeIf { it.isNotBlank() },
                    scanResult.strategyFallbackReason?.takeIf { it.isNotBlank() }
                ).distinct().joinToString("; ").ifBlank { "The requested scan strategy used its safe fallback" }
            }

            val provisionalPreview =
                scanResult.previewClassification == CompilationPreviewClassification.PROVISIONAL
            if (scanResult.visualFallbackUsed || provisionalPreview) {
                fallbackUsed = true
                val provisionalReason =
                    "Provisional preview uses ${scanResult.provisionalTransitionCount} non-confirmed transition(s) " +
                        "with ${scanResult.confirmedTransitionCount} strict confirmation(s); confirmed-only fixture QA is ineligible"
                failureReason = listOfNotNull(failureReason?.takeIf { it.isNotBlank() }, provisionalReason)
                    .joinToString("; ")
            }

            val reportPath = scanResult.reportPath
            jobStore.update(workId) { record ->
                record.copy(
                    candidateCount = scanResult.candidateCount,
                    clipCount = scanResult.segments.size,
                    sourceDurationMs = scanResult.durationMs,
                    completedCheckpointCount = scanResult.completedCheckpointCount,
                    recursiveProbeCount = scanResult.recursiveProbeCount,
                    semanticLeafCount = scanResult.semanticLeafCount,
                    confirmedTransitionCount = scanResult.confirmedTransitionCount,
                    provisionalTransitionCount = scanResult.provisionalTransitionCount,
                    rejectedTransitionCount = scanResult.rejectedTransitionCount,
                    scanReportPath = reportPath.orEmpty(),
                    clipPlanJson = encodeClipPlan(scanResult),
                    previewClassification = scanResult.previewClassification,
                    fallbackUsed = fallbackUsed,
                    fallbackReason = failureReason.orEmpty(),
                    lastSuccessfulStage = "clip plan"
                )
            }

            val windows = scanResult.segments
            benchmark.plan(windows,scanResult.candidateCount,scanResult.confirmedTransitionCount,scanResult.provisionalTransitionCount,scanResult.rejectedTransitionCount,fallbackUsed)
            AppLog.i(applicationContext,"CompilationWorker",
                "[clip plan] candidates=${scanResult.candidateCount} confirmed=${scanResult.confirmedTransitionCount} " +
                "timestamps=${scanResult.candidateTimestampsMs} windows=$windows")
            if (windows.isEmpty()) {
                val decision = decidePipelineTerminalOutcome(
                    candidateCount = scanResult.candidateCount,
                    clipCount = 0,
                    output = null,
                    noResultReason = scanResult.noResultReason.takeUnless { scanResult.scanBudgetReached }
                )
                val message = if (scanResult.candidateCount == 0 && scanResult.scanBudgetReached) {
                    "No transitions detected before scan budget expired"
                } else {
                    scanResult.noResultReason?.message ?: decision.message
                }
                reportPath?.let { augmentReport(it, fallbackUsed, failureReason ?: message) }
                val terminalState = if (decision.kind == PipelineTerminalKind.NO_RESULTS) {
                    CompilationPipelineState.NO_RESULTS
                } else {
                    CompilationPipelineState.FAILED
                }
                jobStore.updateState(workId, terminalState, decision.stage?.name?.lowercase() ?: "finalizing", message, 100)
                val noResults = decision.kind == PipelineTerminalKind.NO_RESULTS
                benchmark.terminal(if(noResults) "no_results" else "failed","clip_plan")
                jobStore.update(workId) { record ->
                    record.copy(
                        candidateCount = scanResult.candidateCount,
                        clipCount = 0,
                        errorStage = decision.stage?.name?.lowercase().orEmpty(),
                        errorType = decision.kind.name,
                        errorMessage = message
                    )
                }
                val terminalPhase = if (terminalState == CompilationPipelineState.NO_RESULTS) "no_results" else "failed"
                setProgressCompat(progress, terminalPhase, message, 100, fallbackUsed)
                setForegroundCompat(progress, terminalPhase, message, 100, fallbackUsed)
                AppLog.i(applicationContext, "CompilationWorker", "[worker] returning ${decision.kind.name.lowercase()}: $message thread=${Thread.currentThread().name}")
                return@withContext Result.failure(
                    workDataOf(
                        KEY_ERROR_MESSAGE to message,
                        KEY_REPORT_PATH to reportPath.orEmpty(),
                        KEY_FALLBACK_USED to fallbackUsed,
                        KEY_NO_TRANSITIONS_DETECTED to noResults,
                        KEY_CHECK_SCAN_AREA to (scanResult.noResultReason == NoResultReason.UNREADABLE_COUNTER),
                        CompilationJobContract.KEY_PIPELINE_STATE to terminalState.name,
                        CompilationJobContract.KEY_ERROR_STAGE to (decision.stage?.name?.lowercase() ?: "finalizing"),
                        CompilationJobContract.KEY_ERROR_TYPE to decision.kind.name
                    )
                )
            }

            setProgressCompat(progress, "export", "Assembling compilation", 55, fallbackUsed)
            setForegroundCompat(progress, "export", "Assembling compilation", 55, fallbackUsed)
            // Export serially: concurrent scanning is allowed, but only one Media3 encoder is active.
            benchmark.exportQueued()
            val renderedOutput = exportMutex.withBatchExport(batchSlot) {
                benchmark.exportStarted()
                engine.renderCompilation(
                sourceUri = sourceUri,
                segments = windows,
                quality = quality,
                format = format,
                transitionStyle = transitionStyle,
                outputFile = expectedOutputFile,
                fastExport = fastExport,
                hybridExport = hybridExport,
                ptsIndex = scanResult.ptsIndex,
                exportTelemetry = benchmark::exportEvent
            ) { message, percent ->
                val exportPercent = percent.coerceIn(55, 95)
                setProgressCompat(progress, "export", message, exportPercent, fallbackUsed)
                setForegroundCompat(progress, "export", message, exportPercent, fallbackUsed)
                if (!isActive) throw CancellationException("Job cancelled")
            }
            }
            benchmark.exportFinished(renderedOutput)
            batchSlot?.reusedOutput = benchmark.reusedOutput()
            outputForCleanup = renderedOutput.file

            setProgressCompat(progress, "verify", "Verifying compilation output", 96, fallbackUsed)
            setForegroundCompat(progress, "verify", "Verifying compilation output", 96, fallbackUsed)
            val metadata = OutputMetadataCapture(renderedOutput.sizeBytes)
            benchmark.verificationStarted()
            val verifiedOutput = engine.verifyCompilationOutput(renderedOutput.file, metadata)
            benchmark.verificationFinished(verifiedOutput, metadata)
            AppLog.i(applicationContext,"CompilationWorker",
                "[verify] output=${verifiedOutput.uri} bytes=${verifiedOutput.sizeBytes} durationMs=${verifiedOutput.durationMs}")
            val evidence = OutputVerificationEvidence(
                uri = verifiedOutput.uri,
                exists = verifiedOutput.file.exists(),
                canOpen = verifiedOutput.file.canRead(),
                sizeBytes = verifiedOutput.sizeBytes,
                metadataReadable = verifiedOutput.durationMs > 0L,
                durationMs = verifiedOutput.durationMs,
                hasVideoTrack = true,
                hasReadPermission = verifiedOutput.file.canRead()
            )
            val decision = decidePipelineTerminalOutcome(
                candidateCount = scanResult.candidateCount,
                clipCount = windows.size,
                output = evidence,
                provisional = provisionalPreview
            )
            check(decision.kind == PipelineTerminalKind.SUCCESS ||
                decision.kind == PipelineTerminalKind.PROVISIONAL_SUCCESS
            ) { decision.message }

            reportPath?.let { augmentReport(it, fallbackUsed, failureReason) }

            val finalReportPath = reportPath
            val failure = if (fallbackUsed) failureReason else null
            val terminalState = if (provisionalPreview) {
                CompilationPipelineState.PROVISIONAL_SUCCEEDED
            } else {
                CompilationPipelineState.SUCCEEDED
            }
            if (!reusedScan && !fallbackUsed && !provisionalPreview) cacheTicket?.validate()
            val terminalPhase = if (provisionalPreview) "provisional_completed" else "completed"
            val completionMessage = decision.message
            val resultBuilder = androidx.work.Data.Builder()
            val result = workDataOf(
                KEY_OUTPUT_PATH to verifiedOutput.file.absolutePath,
                CompilationJobContract.KEY_OUTPUT_URI to verifiedOutput.uri,
                CompilationJobContract.KEY_OUTPUT_SIZE_BYTES to verifiedOutput.sizeBytes,
                CompilationJobContract.KEY_OUTPUT_DURATION_MS to verifiedOutput.durationMs,
                CompilationJobContract.KEY_PIPELINE_STATE to terminalState.name,
                CompilationJobContract.KEY_PREVIEW_CLASSIFICATION to scanResult.previewClassification.name,
                CompilationJobContract.KEY_CONFIRMED_TRANSITION_COUNT to scanResult.confirmedTransitionCount,
                CompilationJobContract.KEY_PROVISIONAL_TRANSITION_COUNT to scanResult.provisionalTransitionCount,
                KEY_FORMAT_ORDINAL to format.ordinal,
                KEY_REPORT_PATH to finalReportPath.orEmpty(),
                KEY_FALLBACK_USED to fallbackUsed,
                KEY_ERROR_MESSAGE to failure.orEmpty()
            )
            jobStore.update(workId) { record ->
                record.copy(
                    state = terminalState,
                    stage = if (provisionalPreview) "provisional succeeded" else "succeeded",
                    progressPercent = 100,
                    progressMessage = completionMessage,
                    completedAtMs = System.currentTimeMillis(),
                    outputUri = verifiedOutput.uri,
                    outputPath = verifiedOutput.file.absolutePath,
                    outputSizeBytes = verifiedOutput.sizeBytes,
                    outputDurationMs = verifiedOutput.durationMs,
                    candidateCount = scanResult.candidateCount,
                    clipCount = windows.size,
                    previewAvailable = true,
                    previewClassification = scanResult.previewClassification,
                    fallbackUsed = fallbackUsed,
                    fallbackReason = failureReason.orEmpty(),
                    lastSuccessfulStage = "preview",
                    errorStage = "",
                    errorType = "",
                    errorMessage = ""
                )
            }
            // Keep verified output intact if cancellation arrives during the optional public copy.
            outputForCleanup = null
            // Record the source/output pair before any authorized original deletion.
            runCatching {
                val history = historyStore
                val displayName = history.resolveDisplayName(sourceUriRaw)
                history.recordSuccess(
                    sourceUri = sourceUriRaw,
                    outputPath = verifiedOutput.file.absolutePath,
                    outputUri = verifiedOutput.uri,
                    displayName = displayName,
                    confirmed = !provisionalPreview && !experimentalTurbo && !reusedScan
                )
            }.onFailure { err ->
                AppLog.w(
                    applicationContext,
                    "CompilationWorker",
                    "[worker] SourceHistoryStore post-success failed (non-fatal)",
                    err
                )
            }

            benchmark.savingStarted()
            val autoStatus = if (automation.options().autoSave) {
                setProgressCompat(progress,"saving","Saving verified output to Movies",97,fallbackUsed,CompilationPipelineState.VERIFYING)
                setForegroundCompat(progress,"saving","Saving verified output to Movies",97,fallbackUsed,CompilationPipelineState.VERIFYING)
                val status = automation.finish(workId,sourceUri,verifiedOutput,format,!provisionalPreview && !experimentalTurbo && !reusedScan,historyStore)
                jobStore.update(workId) { it.copy(state=terminalState, progressPercent=100,
                    progressMessage=status, stage="succeeded") }
                status
            } else "Original kept · manual saving"
            setProgressCompat(progress,terminalPhase,autoStatus,100,fallbackUsed,terminalState)
            setForegroundCompat(progress,terminalPhase,autoStatus,100,fallbackUsed,terminalState)
            AppLog.i(
                applicationContext,
                "CompilationWorker",
                "[worker] returning success terminalKind=${decision.kind.name} confirmed=${scanResult.confirmedTransitionCount} " +
                    "provisional=${scanResult.provisionalTransitionCount} thread=${Thread.currentThread().name}"
            )
            benchmark.savingFinished(autoStatus)
            if (!reusedScan && !fallbackUsed && terminalState == CompilationPipelineState.SUCCEEDED) {
                cacheTicket?.commit()
                benchmark.scanCache(cacheTicket)
            }
            benchmark.terminal(terminalState.name,"completed")
            benchmark.success = true
            Result.success(resultBuilder.putAll(result)
                .putString(CompletionAutomation.KEY_COMPLETION_STATUS,autoStatus).build())
        } catch (cancelled: CancellationException) {
            val observedStopReason = if (android.os.Build.VERSION.SDK_INT >= 31) stopReason else null
            benchmark.terminal(
                "cancelled", jobStore.load()?.takeIf { it.workId == workId }?.stage,
                cancelled, observedStopReason
            )
            outputForCleanup?.takeIf { it.exists() }?.let { partial ->
                runCatching {
                    check(partial.delete()) { "Unable to delete partial output ${partial.absolutePath}" }
                }.onFailure {
                    AppLog.w(applicationContext, "CompilationWorker", "Cancellation cleanup failed: ${partial.absolutePath}", it)
                }
            }
            val decision = decidePipelineTerminalOutcome(0, 0, null, userCancelled = true)
            val cancelledAtPercent = jobStore.load()?.takeIf { it.workId == workId }?.progressPercent ?: 0
            jobStore.updateState(workId, CompilationPipelineState.CANCELLED, "cancelled", decision.message, cancelledAtPercent)
            AppLog.i(applicationContext, "CompilationWorker", "[worker] returning cancelled thread=${Thread.currentThread().name}")
            propagateWorkerCancellation(cancelled)
        } catch (e: Exception) {
            val persistedStage = if (e is ScanSourceException) "source_open"
                else jobStore.load()?.takeIf { it.workId == workId }?.stage.orEmpty().ifBlank { "finalizing" }
            benchmark.terminal("failed",persistedStage,e)
            val policyStage = when {
                "verify" in persistedStage -> PipelineTerminalStage.VERIFYING
                "export" in persistedStage || "mux" in persistedStage -> PipelineTerminalStage.EXPORTING
                "clip" in persistedStage || "plan" in persistedStage -> PipelineTerminalStage.BUILDING_CLIP_PLAN
                else -> PipelineTerminalStage.FINALIZING
            }
            val decision = decidePipelineTerminalOutcome(
                candidateCount = 1,
                clipCount = 1,
                output = null,
                failure = PipelineStageFailure(policyStage, e, isTransient = false)
            )
            recordHandledWorkerFailure(applicationContext, "CompilationWorker", "[$persistedStage] Compilation failed", e)
            jobStore.updateState(workId, CompilationPipelineState.FAILED, persistedStage, decision.message, 100)
            jobStore.update(workId) { record ->
                record.copy(errorStage = persistedStage, errorType = e::class.java.name, errorMessage = decision.message)
            }
            AppLog.i(applicationContext, "CompilationWorker", "[worker] returning failure: ${decision.message} thread=${Thread.currentThread().name}")
            Result.failure(workDataOf(
                KEY_ERROR_MESSAGE to decision.message,
                KEY_FALLBACK_USED to fallbackUsed,
                CompilationJobContract.KEY_PIPELINE_STATE to CompilationPipelineState.FAILED.name,
                CompilationJobContract.KEY_ERROR_STAGE to persistedStage,
                CompilationJobContract.KEY_ERROR_TYPE to e::class.java.name
            ))
        } finally {
            runCatching { benchmark.save() }
            engine.close()
        }
    }

    private suspend fun runScanWithMode(
        workId: String,
        refinementLimit: Int?,
        sourceUri: Uri,
        scanWindow: ScanWindow,
        scanIntervalMs: Long,
        scannerProfileId: String?,
        indexedRefinement: Boolean = false,
        cacheTicket: VerifiedScanReuse.Ticket? = null,
        progress: (CompilationPipelineState, String, Int) -> Unit
    ): ScanTaskResult = withContext(Dispatchers.IO) {
        return@withContext try {
            val bridge = CanonicalScannerBridge(applicationContext, refinementLimit, indexedRefinement)
            bridge.verifiedScan = cacheTicket
            val result = bridge.scan(
                sourceUri = sourceUri,
                scanWindow = scanWindow,
                requestedIntervalMs = scanIntervalMs,
                requestedProfileId = scannerProfileId,
                progress = progress,
                coreActivity = { event -> CoreActivityTelemetry.emit(workId, event) }
            )
            ScanTaskResult(
                success = true,
                segments = result.segments,
                durationMs = result.videoDurationMs,
                reportPath = result.reportPath,
                candidateCount = result.candidateCount,
                candidateTimestampsMs = result.candidateTimestampsMs,
                scanBudgetReached = false,
                visualFallbackUsed = false,
                confirmedTransitionCount = result.transitionSummaries.size,
                provisionalTransitionCount = 0,
                rejectedTransitionCount = result.rejectedTransitionCount,
                completedCheckpointCount = result.completedCheckpointCount,
                strategyFallbackUsed = result.strategyFallbackUsed,
                strategyFallbackReason = result.strategyFallbackReason,
                recursiveProbeCount = 0,
                semanticLeafCount = result.candidateCount,
                previewClassification = if (result.transitionSummaries.isEmpty()) {
                    CompilationPreviewClassification.NONE
                } else {
                    CompilationPreviewClassification.CONFIRMED
                },
                transitionSummaries = result.transitionSummaries,
                noResultReason = result.noResultReason,
                ptsIndex = result.ptsIndex
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            recordHandledWorkerFailure(applicationContext, "CompilationWorker", "Scan stage failed", e)
            ScanTaskResult(
                success = false,
                segments = emptyList(),
                durationMs = 0L,
                reportPath = null,
                failureReason = e.message,
                failure = e
            )
        }
    }

    private fun augmentReport(path: String, fallbackUsed: Boolean, failureReason: String?) {
        if (path.isBlank()) return
        try {
            val file = File(path)
            if (!file.exists()) return
            val json = JSONObject(file.readText())
            json.put(KEY_FALLBACK_USED, fallbackUsed)
            if (failureReason != null) {
                json.put("failureReason", failureReason)
            }
            val temporary = File(file.parentFile, ".${file.name}.worker.tmp")
            if (temporary.exists()) temporary.delete()
            temporary.writeText(json.toString(2))
            Os.rename(temporary.absolutePath, file.absolutePath)
        } catch (failure: Exception) {
            recordHandledWorkerFailure(applicationContext, "CompilationWorker", "Scan report update failed", failure)
        }
    }

    private fun encodeClipPlan(result: ScanTaskResult): String = JSONObject().apply {
        put("schemaVersion", 1)
        put("classification", result.previewClassification.name)
        put("confirmedTransitionCount", result.confirmedTransitionCount)
        put("provisionalTransitionCount", result.provisionalTransitionCount)
        put("rejectedTransitionCount", result.rejectedTransitionCount)
        put("sourceDurationMs", result.durationMs)
        put("candidateTimestampsMs", JSONArray().apply {
            result.candidateTimestampsMs.forEach(::put)
        })
        put("transitionSummaries", transitionSummariesJson(result.transitionSummaries))
        put("segments", JSONArray().apply {
            result.segments.forEach { segment ->
                put(JSONObject().apply {
                    put("startMs", segment.startMs)
                    put("endMs", segment.endMs)
                    put("durationMs", (segment.endMs - segment.startMs).coerceAtLeast(0L))
                })
            }
        })
    }.toString()

    private fun parseScanWindow(raw: String?): ScanWindow {
        if (raw.isNullOrBlank()) {
            return ScanWindow(0.0f, 0.8f, 0.10f, 0.30f)
        }
        return runCatching {
            val json = JSONObject(raw)
            ScanWindow(
                (json.optDouble("xPercent", 0.0).toFloat()),
                (json.optDouble("yPercent", 0.8).toFloat()),
                (json.optDouble("widthPercent", 0.1).toFloat()),
                (json.optDouble("heightPercent", 0.3).toFloat())
            )
        }.getOrNull() ?: ScanWindow(0.0f, 0.8f, 0.10f, 0.30f)
    }

    @Synchronized
    private fun setProgressCompat(
        progress: VideoProgress,
        phase: String,
        message: String,
        percent: Int,
        fallbackUsed: Boolean = false,
        pipelineState: CompilationPipelineState = pipelineStateForProgressPhase(phase)
    ) {
        if (percent < 0 || percent > 100) return
        val safePercent = maxOf(progress.percent,percent)
        val now = android.os.SystemClock.elapsedRealtime()
        if (phase == progress.stage && safePercent < 100 && now-progress.lastProgressTime < 250L) return
        progress.stage = phase
        progress.lastProgressTime = now
        progress.percent = safePercent
        AppLog.i(applicationContext, "CompilationWorker", "[${progress.item?.name ?: "single"}][$phase] $message ($safePercent%) fallback=$fallbackUsed")
        CompilationJobStore(applicationContext).updateState(
            progress.item?.id?.toString() ?: id.toString(),
            pipelineState,
            phase,
            message,
            safePercent
        )
        publishProgressData(progress, phase, message, safePercent, fallbackUsed, pipelineState)
    }

    private fun publishProgressData(
        progress: VideoProgress,
        phase: String,
        message: String,
        percent: Int,
        fallbackUsed: Boolean = false,
        pipelineState: CompilationPipelineState = pipelineStateForProgressPhase(phase)
    ) {
        val data = if (batchTotal > 0) workDataOf(
            BatchQueue.KEY_ACTIVE_ITEMS to encodeLiveBatchItems(liveItems()),
            KEY_PROGRESS_PHASE to phase,
            KEY_PROGRESS_MESSAGE to message.take(512),
            KEY_PROGRESS_PERCENT to batchOverallPercent(),
            KEY_FALLBACK_USED to fallbackUsed,
            CompilationJobContract.KEY_PIPELINE_STATE to pipelineState.name
        ) else workDataOf(
            KEY_PROGRESS_PHASE to phase,
            KEY_PROGRESS_MESSAGE to message,
            KEY_PROGRESS_PERCENT to percent,
            KEY_FALLBACK_USED to fallbackUsed,
            CompilationJobContract.KEY_PIPELINE_STATE to pipelineState.name
        )
        setProgressAsync(data)
    }

    @Synchronized
    private fun setForegroundCompat(
        progress: VideoProgress,
        phase: String,
        message: String,
        percent: Int,
        fallbackUsed: Boolean = false,
        pipelineState: CompilationPipelineState = pipelineStateForProgressPhase(phase)
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (phase == progress.lastNotificationStage && percent < 100 && now-progress.lastNotificationTime < 1000L) return
        progress.lastNotificationStage = phase
        progress.lastNotificationTime = now
        val safePercent = maxOf(progress.percent, percent)
        val notification = compileNotification(phase, message, safePercent)
        // The whole batch stays in a single WorkManager foreground service.
        setForegroundAsync(createForegroundInfo(notification))
    }

    private fun progressPhaseForState(state: CompilationPipelineState, scanMode: ScanMode): String = when (state) {
        CompilationPipelineState.COARSE_SCAN -> if (scanMode == ScanMode.Experimental) "experimental scan" else "stable scan"
        CompilationPipelineState.REFINING -> "refining"
        CompilationPipelineState.FINALIZING -> "finalizing"
        CompilationPipelineState.BUILDING_CLIP_PLAN -> "clip plan"
        CompilationPipelineState.EXPORTING -> "export"
        CompilationPipelineState.VERIFYING -> "verify"
        CompilationPipelineState.NO_RESULTS -> "no_results"
        CompilationPipelineState.CANCELLED -> "cancelled"
        CompilationPipelineState.FAILED -> "failed"
        CompilationPipelineState.SUCCEEDED -> "completed"
        CompilationPipelineState.PROVISIONAL_SUCCEEDED -> "provisional_completed"
        CompilationPipelineState.QUEUED -> "queued"
        else -> "preparing"
    }

    private fun compileNotification(phase: String, message: String, percent: Int): android.app.Notification {
        ensureNotificationChannel()
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        return NotificationCompat.Builder(applicationContext, COMPILATION_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (batchTotal > 0) "$batchFinished of $batchTotal finished · ${activeProgress.size} active" else "Compilation: $phase")
            .setContentText(if (batchTotal > 0) activeProgress.values.joinToString(" · ") { "${it.item?.name?.take(60)}: ${it.stage} ${it.percent}%" }.ifBlank { message } else message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (batchTotal > 0) activeProgress.values.joinToString("\n") { "${it.item?.name?.take(60)}: ${it.stage} ${it.percent}%" }.ifBlank { message } else message))
            .setContentIntent(intent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, if (batchTotal > 0) batchOverallPercent() else percent.coerceIn(0, 100), false)
            .addAction(android.R.drawable.ic_delete, "Cancel", cancelIntent)
            .build()
    }

    private fun createForegroundInfo(notification: android.app.Notification): ForegroundInfo =
        createCompilationForegroundInfo(notification)

    private fun promoteToForeground(phase: String, message: String, percent: Int): Result? {
        return try {
            val notification = compileNotification(phase, message, percent)
            val promoted = awaitForegroundPromotion(
                setForegroundAsync(createForegroundInfo(notification))
            ) { failure ->
                recordHandledWorkerFailure(
                    applicationContext,
                    "CompilationWorker",
                    "Foreground promotion failed",
                    failure
                )
            }
            if (promoted) null else foregroundPromotionFailureResult()
        } catch (cancelled: CancellationException) {
            propagateWorkerCancellation(cancelled)
        } catch (failure: RuntimeException) {
            recordHandledWorkerFailure(
                applicationContext,
                "CompilationWorker",
                "Foreground promotion failed",
                failure
            )
            foregroundPromotionFailureResult()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = manager.getNotificationChannel(COMPILATION_NOTIFICATION_CHANNEL_ID)
        if (existing != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                COMPILATION_NOTIFICATION_CHANNEL_ID,
                "Compilation progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
        )
    }

    private data class ScanTaskResult(
        val success: Boolean,
        val segments: List<SegmentWindow>,
        val durationMs: Long,
        val reportPath: String?,
        val failureReason: String? = null,
        val failure: Throwable? = null,
        val candidateCount: Int = 0,
        val candidateTimestampsMs: List<Long> = emptyList(),
        val scanBudgetReached: Boolean = false,
        val noResultReason: NoResultReason? = null,
        val visualFallbackUsed: Boolean = false,
        val confirmedTransitionCount: Int = 0,
        val provisionalTransitionCount: Int = 0,
        val rejectedTransitionCount: Int = 0,
        val completedCheckpointCount: Int = 0,
        val strategyFallbackUsed: Boolean = false,
        val strategyFallbackReason: String? = null,
        val recursiveProbeCount: Int = 0,
        val semanticLeafCount: Int = 0,
        val previewClassification: CompilationPreviewClassification = CompilationPreviewClassification.NONE,
        val transitionSummaries: List<ScanTransitionSummary> = emptyList(),
        val ptsIndex: com.hughbechainez.numberchangedetector.scanner.PtsIndex? = null
    )

    companion object {
        const val KEY_SOURCE_URI = "sourceUri"
        const val KEY_SCAN_WINDOW = "scanWindow"
        const val KEY_SCAN_MODE = "scanMode"
        const val KEY_CHECKPOINT_INTERVAL_MS = "checkpointIntervalMs"
        const val KEY_SCANNER_PROFILE_ID = "scannerProfileId"
        const val KEY_EXPERIMENTAL_DOWNSCALE = "experimentalDownscale"
        const val KEY_QUALITY_ORDINAL = "qualityOrdinal"
        const val KEY_FORMAT_ORDINAL = "formatOrdinal"
        const val KEY_TRANSITION_STYLE_ORDINAL = "transitionStyleOrdinal"
        const val KEY_VIDEO_ROTATION = "videoRotation"
        const val KEY_PROGRESS_PHASE = "progressPhase"
        const val KEY_PROGRESS_MESSAGE = "progressMessage"
        const val KEY_PROGRESS_PERCENT = "progressPercent"
        const val KEY_OUTPUT_PATH = "outputPath"
        const val KEY_REPORT_PATH = "reportPath"
        const val KEY_FALLBACK_USED = "fallbackUsed"
        const val KEY_NO_TRANSITIONS_DETECTED = "noTransitionsDetected"
        const val KEY_CHECK_SCAN_AREA = "checkScanArea"
        const val KEY_ERROR_MESSAGE = "errorMessage"

    }
}

internal fun monotonicProgressPercent(previous: Int, requested: Int): Int =
    maxOf(previous.coerceIn(0, 100), requested.coerceIn(0, 100))
