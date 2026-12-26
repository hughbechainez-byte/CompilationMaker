package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import com.hughbechainez.numberchangedetector.scanner.CornerNumberTransitionDetector
import com.hughbechainez.numberchangedetector.scanner.CoreActivityEvent
import com.hughbechainez.numberchangedetector.scanner.DetectionProgress
import com.hughbechainez.numberchangedetector.scanner.DigitEvidence
import com.hughbechainez.numberchangedetector.scanner.DigitRecognitionStatus
import com.hughbechainez.numberchangedetector.scanner.ScanProfile as DetectorScanProfile
import com.hughbechainez.numberchangedetector.scanner.ScanWindow as DetectorScanWindow
import com.hughbechainez.numberchangedetector.scanner.StatePoint
import com.hughbechainez.numberchangedetector.scanner.TransitionDetectionRequest
import com.hughbechainez.numberchangedetector.scanner.TransitionDetectionResult
import com.hughbechainez.numberchangedetector.scanner.PtsIndex
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private fun JSONObject.putFinite(key: String, value: Float, fallback: Float = 0f) {
    put(key, if (value.isFinite()) value else fallback)
}

internal data class ScanTransitionSummary(
    val eventBoundaryMs: Long,
    val actualFramePtsMs: Long,
    val fromNumber: Int?,
    val toNumber: Int,
    val confidence: Float,
    val confirmation: String
)

internal data class CanonicalScanBridgeResult(
    val segments: List<SegmentWindow>,
    val videoDurationMs: Long,
    val reportPath: String,
    val candidateCount: Int,
    val candidateTimestampsMs: List<Long>,
    val rejectedTransitionCount: Int,
    val completedCheckpointCount: Int,
    val strategyFallbackUsed: Boolean,
    val strategyFallbackReason: String?,
    val transitionSummaries: List<ScanTransitionSummary>,
    val ptsIndex: PtsIndex? = null,
    val noResultReason: NoResultReason? = null
)

internal enum class NoResultReason(val message: String) {
    UNREADABLE_COUNTER("No numbers were readable. Check that the scan area contains the counter."),
    READ_ERRORS("Some frames could not be read and no numbers were found. Check playback and retry."),
    NO_CHANGE("No transition candidates were detected"),
    UNCONFIRMED("No counter changes could be confirmed. Check the scan area or try a shorter interval.")
}

// Use the actual OCR observations. A gap filled by despiking is not a readable checkpoint.
internal fun noResultReason(checkpoints: List<StatePoint>, candidates: Int): NoResultReason {
    if (candidates > 0) return NoResultReason.UNCONFIRMED
    if (checkpoints.any { it.evidence?.parsedNumber != null }) return NoResultReason.NO_CHANGE
    if (checkpoints.isNotEmpty() && checkpoints.all {
            val status = it.evidence?.status
            status == DigitRecognitionStatus.NO_TEXT || status == DigitRecognitionStatus.NO_VALID_INTEGER
        }) return NoResultReason.UNREADABLE_COUNTER
    return NoResultReason.READ_ERRORS
}

internal data class CanonicalScanProgress(
    val state: CompilationPipelineState,
    val message: String,
    val percent: Int
)

/**
 * The sole production adapter for the imported v0.6.1 PTS-aware scanner.
 * The scanner owns rotation normalization, so the ROI supplied here is display-upright.
 */
internal class CanonicalScannerBridge(private val context: Context, private val refinementLimit: Int? = null, private val indexedRefinement: Boolean = false) {
    // Only a worker with a verified source identity may opt into cross-job reuse.
    // Direct scanner calls and regression fixtures always measure a fresh run.
    internal var verifiedScan: VerifiedScanReuse.Ticket? = null

    suspend fun scan(
        sourceUri: Uri,
        scanWindow: ScanWindow,
        requestedIntervalMs: Long,
        requestedProfileId: String?,
        progress: (CompilationPipelineState, String, Int) -> Unit,
        coreActivity: (CoreActivityEvent) -> Unit = {}
    ): CanonicalScanBridgeResult {
        val profile = canonicalProfileFor(requestedIntervalMs, requestedProfileId)
        val fast30 = profile == DetectorScanProfile.FAST || profile == DetectorScanProfile.FAST_REUSE
        val turbo = profile == DetectorScanProfile.FAST_TURBO_45
        val hyper = profile == DetectorScanProfile.HYPER_15 || profile == DetectorScanProfile.HYPER_10
        val legacyFast = profile == DetectorScanProfile.PIXEL_10_MEDIUM_RISK_SUPERFAST_30S
        val targetFrameWidthPx = when {
            turbo || hyper -> 256
            fast30 || legacyFast -> 320
            profile == DetectorScanProfile.QUICK_5_MIN -> 384
            else -> 640
        }
        val effectiveParallelism = canonicalAdaptiveRefinementParallelism(context)
            .coerceAtMost(if (profile == DetectorScanProfile.FAST) 2 else 3)
            .coerceAtMost(refinementLimit ?: Int.MAX_VALUE).coerceAtLeast(1)
        val cached = if (profile == DetectorScanProfile.FAST_REUSE) verifiedScan?.read() else null
        if (cached != null) {
            progress(CompilationPipelineState.BUILDING_CLIP_PLAN, "Reusing confirmed cuts from this unchanged video", 54)
        }
        val result = cached ?: CornerNumberTransitionDetector(context).detectWithCoreActivity(
            request = TransitionDetectionRequest(
                sourceUri = sourceUri,
                roi = DetectorScanWindow(
                    xFraction = scanWindow.xPercent,
                    yFraction = scanWindow.yPercent,
                    widthFraction = scanWindow.widthPercent,
                    heightFraction = scanWindow.heightPercent
                ),
                profile = profile,
                targetFrameWidthPx = targetFrameWidthPx,
                fallbackFrameWidthPx = 640,
                maxParallelRefinements = effectiveParallelism,
                useKeyframeCoarseSeeking = fast30 || legacyFast || turbo || hyper,
                retryFailedBracketsWithExact = fast30 || turbo || hyper,
                indexedRefinement = indexedRefinementEnabled(profile, indexedRefinement)
            ),
            onProgress = { detectorProgress ->
                val mapped = mapCanonicalProgress(detectorProgress)
                progress(mapped.state, mapped.message, mapped.percent)
            },
            onCoreActivity = { event -> coreActivity(event) }
        )
        if (cached == null) verifiedScan?.stage(result)
        val plan = mapCanonicalResult(result)
        AppLog.i(
            context,
            "CanonicalScannerBridge",
            "[canonical] completed profile=${profile.name} requestedProfile=${requestedProfileId ?: profile.name} " +
                "lanes=$effectiveParallelism coarseWidth=$targetFrameWidthPx " +
                "decodedFrames=${result.metrics.decodedFrameCount} ocrCalls=${result.metrics.ocrInferenceCount} " +
                "checkpointCount=${result.metrics.checkpointCount} transitions=${result.transitions.size}"
        )
        val reportPath = persistCanonicalReport(context, result, plan)
        return plan.copy(reportPath = reportPath)
    }
}

internal fun indexedRefinementEnabled(profile: DetectorScanProfile, requested: Boolean): Boolean =
    requested || when (profile) {
        DetectorScanProfile.FAST,
        DetectorScanProfile.FAST_REUSE,
        DetectorScanProfile.FAST_TURBO_45,
        DetectorScanProfile.HYPER_15,
        DetectorScanProfile.HYPER_10 -> true
        else -> false
    }

internal fun canonicalProfileFor(
    requestedIntervalMs: Long,
    requestedProfileId: String? = null
): DetectorScanProfile = requestedProfileId
    ?.let { profileId -> runCatching { DetectorScanProfile.valueOf(profileId) }.getOrNull() }
    ?: when {
    // Preserve the v0.6.1 scanner's explicit fast/accurate compatibility choices.
    requestedIntervalMs == 500L -> DetectorScanProfile.FAST
    requestedIntervalMs == 250L -> DetectorScanProfile.PRECISE
    requestedIntervalMs <= DetectorScanProfile.PRECISE.checkpointIntervalMs -> DetectorScanProfile.PRECISE
    requestedIntervalMs <= DetectorScanProfile.BALANCED.checkpointIntervalMs -> DetectorScanProfile.BALANCED
    else -> DetectorScanProfile.FAST
}

internal fun canonicalProfileLabel(profile: DetectorScanProfile): String = when (profile) {
    DetectorScanProfile.FAST -> "Fast 30s · Rescan"
    DetectorScanProfile.FAST_REUSE -> "Fast 30s · Adaptive"
    DetectorScanProfile.FAST_TURBO_45 -> "Turbo 45s · Experimental"
    DetectorScanProfile.HYPER_15 -> "HyperFast 15s · Prototype"
    DetectorScanProfile.HYPER_10 -> "HyperFast 10s · Prototype"
    DetectorScanProfile.MONOTONIC_3_MIN -> "Pixel 10 Experimental - MONOTONIC 3m"
    DetectorScanProfile.QUICK_5_MIN -> "Pixel 10 Experimental - QUICK 5m"
    DetectorScanProfile.PIXEL_10_MEDIUM_RISK_SUPERFAST_30S -> "Pixel 10 Experimental - MEDIUM RISK - Superfast 30s"
    DetectorScanProfile.BALANCED -> "Canonical Balanced PTS (10s)"
    DetectorScanProfile.PRECISE -> "Canonical Precise PTS (3s)"
}

internal fun canonicalAdaptiveRefinementParallelism(context: Context): Int {
    val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    val thermalSevere = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        (power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_SEVERE
    } else false
    if (thermalSevere) return 1
    return when {
        cores >= 8 -> 3
        cores >= 4 -> 2
        else -> 1
    }
}

internal fun mapCanonicalProgress(progress: DetectionProgress): CanonicalScanProgress {
    val state = when (progress.phase) {
        "preflight" -> CompilationPipelineState.PREPARING
        "coarse_scan" -> CompilationPipelineState.COARSE_SCAN
        "refining" -> CompilationPipelineState.REFINING
        "completed" -> CompilationPipelineState.BUILDING_CLIP_PLAN
        else -> CompilationPipelineState.PREPARING
    }
    // Scanning occupies 0..54 in the existing worker; export starts at 55.
    val percent = (progress.percent.coerceIn(0, 100) * 54 / 100).coerceIn(0, 54)
    return CanonicalScanProgress(state, progress.message, percent)
}

internal fun mapCanonicalResult(result: TransitionDetectionResult): CanonicalScanBridgeResult {
    val transitions = result.transitions.sortedBy { it.actualFramePtsMs }
    val timestamps = transitions.map { it.actualFramePtsMs }.distinct()
    val summaries = transitions.map { mark ->
        ScanTransitionSummary(
            eventBoundaryMs = mark.eventBoundaryMs,
            actualFramePtsMs = mark.actualFramePtsMs,
            fromNumber = mark.fromNumber,
            toNumber = mark.toNumber,
            confidence = mark.confidence,
            confirmation = mark.confirmation
        )
    }
    val candidateCount = maxOf(result.metrics.candidateCount, transitions.size)
    val strategyFallbackReason = result.warnings.firstOrNull {
        it.startsWith(CANONICAL_MONOTONIC_FALLBACK_WARNING_PREFIX) || it.startsWith("Turbo 45s fell back") ||
            it.startsWith("Counter recovery used ")
    }
    return CanonicalScanBridgeResult(
        segments = planExactTransitionSegments(timestamps, result.videoDurationMs),
        videoDurationMs = result.videoDurationMs,
        reportPath = "",
        candidateCount = candidateCount,
        candidateTimestampsMs = timestamps,
        rejectedTransitionCount = (candidateCount - transitions.size).coerceAtLeast(0),
        completedCheckpointCount = result.metrics.checkpointCount,
        strategyFallbackUsed = strategyFallbackReason != null,
        strategyFallbackReason = strategyFallbackReason,
        transitionSummaries = summaries,
        ptsIndex = result.ptsIndex,
        noResultReason = if (timestamps.isEmpty()) noResultReason(result.checkpoints, candidateCount) else null
    )
}

private fun persistCanonicalReport(
    context: Context,
    result: TransitionDetectionResult,
    plan: CanonicalScanBridgeResult
): String {
    val reportDir = File(context.filesDir, "scan_reports")
    check(reportDir.isDirectory || reportDir.mkdirs() || reportDir.isDirectory) { "Could not create scan report directory" }
    val output = File(reportDir, "scan-${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}.json")
    val temporary = File(reportDir, ".${output.name}.tmp")
    if (temporary.exists()) temporary.delete()
    temporary.writeText(canonicalReportJson(result, plan, System.currentTimeMillis()).toString(2))
    check(temporary.renameTo(output)) { "Could not atomically publish scan report ${output.absolutePath}" }
    return output.absolutePath
}

internal fun canonicalReportJson(
    result: TransitionDetectionResult,
    plan: CanonicalScanBridgeResult,
    savedAtMs: Long
): JSONObject = JSONObject().apply {
    val rejected = plan.rejectedTransitionCount
    val effectiveProfile = if (plan.strategyFallbackUsed) DetectorScanProfile.FAST else result.profile
    put("schemaVersion", result.schemaVersion)
    put("sourceUri", result.sourceUri)
    put("profileLabel", canonicalProfileLabel(result.profile))
    put("requestedProfileLabel", canonicalProfileLabel(result.profile))
    put("effectiveProfileLabel", canonicalProfileLabel(effectiveProfile))
    put("scannerMode", ScanMode.StableCheckpoint.name)
    val reused = result.metrics.diagnosticMetrics["verifiedScanReuse"] == 1L
    put("reusedScan", reused)
    put("frameProvider", if (reused) "verified_scan_reuse" else "MediaRetrieverFrameSampler")
    put("frameProviderFallbackReason", JSONObject.NULL)
    put("checkpointIntervalMs", effectiveProfile.checkpointIntervalMs)
    put("requestedCheckpointIntervalMs", result.profile.checkpointIntervalMs)
    put("effectiveCheckpointIntervalMs", effectiveProfile.checkpointIntervalMs)
    putFinite("scanSpeedMultiple", result.metrics.videoToWallSpeed)
    put("experimentalDownscaleSize", 0)
    put("videoDurationMs", result.videoDurationMs)
    put("wallClockScanMs", result.metrics.wallClockMs)
    put("candidateWindows", result.metrics.candidateCount)
    put("coarseSampleCount", result.metrics.checkpointCount)
    put("acceptedTransitions", result.transitions.size)
    put("rejectedCandidates", rejected)
    plan.noResultReason?.let { put("noResultReason", it.name) }
    put("fallbackUsed", plan.strategyFallbackUsed)
    put("failureReason", plan.strategyFallbackReason ?: JSONObject.NULL)
    put("ocrCallCount", result.metrics.ocrInferenceCount)
    put("frameStepMs", effectiveProfile.checkpointIntervalMs)
    put("candidatesFound", result.metrics.candidateCount)
    put("mode", ScanMode.StableCheckpoint.name)
    put("durationMs", result.videoDurationMs)
    put("transitionsFound", result.transitions.size)
    put("scannerVersion", result.metrics.scannerVersion)
    put("scannerEngine", "number-change-detector-v0.6.1")
    put("scannerOwnership", "CompilationMaker canonical scanner module")
    put("metrics", JSONObject().apply {
        put("wallClockMs", result.metrics.wallClockMs)
        put("checkpointCount", result.metrics.checkpointCount)
        put("decodedFrameCount", result.metrics.decodedFrameCount)
        put("ocrInferenceCount", result.metrics.ocrInferenceCount)
        put("reusedRoiCount", result.metrics.reusedRoiCount)
        put("diagnostics",JSONObject(result.metrics.diagnosticMetrics))
        put("candidateCount", result.metrics.candidateCount)
        put("confirmedTransitionCount", result.metrics.confirmedTransitionCount)
        put("acceptedTransitions", result.transitions.size)
        put("rejectedCandidates", rejected)
        putFinite("throughputVideoToWall", result.metrics.videoToWallSpeed)
        put("scanRate20xGateMet", result.metrics.videoToWallSpeed >= 20f)
        put("scanRate30xGateMet", result.metrics.videoToWallSpeed >= 30f)
    })
    put("clipPlan", JSONObject().apply {
        put("policy", "exact-semantic-windows-v1")
        put("resultClassification", if (plan.transitionSummaries.isEmpty()) "NONE" else "CONFIRMED")
        put("clipCount", plan.segments.size)
        put("totalDurationMs", expectedCompilationDurationMs(plan.segments))
        put("transitionSummaries", transitionSummariesJson(plan.transitionSummaries))
        put("segments", JSONArray().apply {
            plan.segments.forEach { segment ->
                put(JSONObject().apply {
                    put("startMs", segment.startMs)
                    put("endMs", segment.endMs)
                    put("durationMs", (segment.endMs - segment.startMs).coerceAtLeast(0L))
                })
            }
        })
    })
    put("candidateConfirmations", JSONArray())
    put("checkpointTimeline", JSONArray().apply {
        result.checkpoints.forEach { put(statePointJson(it)) }
    })
    put("recursiveStateEvidence", JSONArray())
    put("transitionMarks", JSONArray().apply {
        result.transitions.sortedBy { it.actualFramePtsMs }.forEach { mark ->
            put(JSONObject().apply {
                put("eventBoundaryMs", mark.eventBoundaryMs)
                put("actualFramePtsMs", mark.actualFramePtsMs)
                put("fromNumber", mark.fromNumber ?: JSONObject.NULL)
                put("toNumber", mark.toNumber)
                putFinite("confidence", mark.confidence)
                put("confirmation", mark.confirmation)
                put("requestedCutStartMs", (mark.actualFramePtsMs - 10_000L).coerceAtLeast(0L))
                put("requestedCutEndMs", (mark.actualFramePtsMs + 30_000L).coerceAtMost(result.videoDurationMs))
                put("candidateReason", "sparse-checkpoint-pts")
                putFinite("candidatePeakScore", mark.confidence)
                put("evidence", JSONArray().apply { mark.evidence.forEach { put(evidenceJson(it)) } })
            })
        }
    })
    put("scanWindow", JSONObject().apply {
        put("coordinateSpace", "display-upright")
        putFinite("xPercent", result.roi.xFraction)
        putFinite("yPercent", result.roi.yFraction)
        putFinite("widthPercent", result.roi.widthFraction)
        putFinite("heightPercent", result.roi.heightFraction)
    })
    put("warnings", JSONArray(result.warnings))
    put("savedAtMs", savedAtMs)
}

private const val CANONICAL_MONOTONIC_FALLBACK_WARNING_PREFIX =
    "Monotonic turbo fell back to the proven 30-second scan:"

internal fun transitionSummariesJson(summaries: List<ScanTransitionSummary>): JSONArray = JSONArray().apply {
    summaries.forEach { summary ->
        put(JSONObject().apply {
            put("eventBoundaryMs", summary.eventBoundaryMs)
            put("actualFramePtsMs", summary.actualFramePtsMs)
            put("fromNumber", summary.fromNumber ?: JSONObject.NULL)
            put("toNumber", summary.toNumber)
            putFinite("confidence", summary.confidence)
            put("confirmation", summary.confirmation)
        })
    }
}

private fun statePointJson(point: StatePoint): JSONObject = JSONObject().apply {
    put("timeMs", point.timeMs)
    put("source", "coarse-checkpoint")
    put("value", point.value ?: JSONObject.NULL)
    point.evidence?.let { put("evidence", evidenceJson(it)) }
}

private fun evidenceJson(evidence: DigitEvidence): JSONObject = JSONObject().apply {
    put("requestedTimeMs", evidence.requestedTimeMs)
    put("actualFramePtsMs", evidence.actualFramePtsMs ?: JSONObject.NULL)
    put("parsedNumber", evidence.parsedNumber ?: JSONObject.NULL)
    put("rawText", evidence.rawText)
    putFinite("confidence", evidence.confidence)
    put("branch", evidence.branch)
    put("status", evidence.status.name)
    put("elapsedMs", evidence.elapsedMs)
    put("topologyDecision", evidence.topologyDecision ?: JSONObject.NULL)
}
