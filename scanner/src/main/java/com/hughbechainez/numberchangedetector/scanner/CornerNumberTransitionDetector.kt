package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class CornerNumberTransitionDetector(
    context: Context,
    private val samplerFactory: (android.net.Uri) -> FrameSampler = { MediaRetrieverFrameSampler(context, it) },
    private val recognizerFactory: () -> DigitRecognizer = { MlKitDigitRecognizer() }
) : TransitionDetector {

    private data class RecognitionLane(
        val sampler: FrameSampler,
        val recognizer: DigitRecognizer,
        val targetFrameWidthPx: Int,
        val coarseCache: HashMap<Long, DigitEvidence> = HashMap(),
        val exactCache: HashMap<Long, DigitEvidence> = HashMap(),
        val aggressiveSatisfied: MutableSet<Long> = HashSet(),
        val pixels: RoiRecognitionCache = RoiRecognitionCache(),
        val owned: Boolean = true,
        val allowPixelReuse: Boolean = true
    ) : AutoCloseable {
        var lastCoarseThumb: IntArray? = null
        var lastCoarseEvidence: DigitEvidence? = null
        var lastCoarseWidth: Int = 0
        var lastCoarseHeight: Int = 0
        var coarsePixelBuffer: IntArray = IntArray(0)

        override fun close() {
            if (!owned) return
            recognizer.close()
            sampler.close()
        }
    }

    override suspend fun detect(
        request: TransitionDetectionRequest,
        onProgress: suspend (DetectionProgress) -> Unit
    ): TransitionDetectionResult = detectWithCoreActivity(request, onProgress)

    suspend fun detectWithCoreActivity(
        request: TransitionDetectionRequest,
        onProgress: suspend (DetectionProgress) -> Unit = {},
        onCoreActivity: suspend (CoreActivityEvent) -> Unit = {}
    ): TransitionDetectionResult {
        val started = android.os.SystemClock.elapsedRealtime()
        val warnings = ArrayList<String>()
        val decodedFrames = AtomicInteger(0)
        val ocrInferences = AtomicInteger(0)
        val reusedCrops = AtomicInteger(0)
        val coarseOverlays = CoarseOverlayCache()
        val telemetry=java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.atomic.AtomicLong>()
        fun count(key:String,value:Long=1L) { telemetry.computeIfAbsent(key) { java.util.concurrent.atomic.AtomicLong() }.addAndGet(value) }
        fun now()=android.os.SystemClock.elapsedRealtime()
        count("requestedParallelLanes",request.maxParallelRefinements.toLong())
        count("coarseWidthPx",request.targetFrameWidthPx.toLong())
        count("fallbackWidthPx",request.fallbackFrameWidthPx.toLong())
        val turbo45 = request.profile in setOf(ScanProfile.FAST_TURBO_45,ScanProfile.HYPER_15,ScanProfile.HYPER_10)
        val reusePixels = request.profile == ScanProfile.FAST_REUSE || turbo45
        val roi = request.roi.normalized()

        fun newBoundSampler(uri: android.net.Uri): FrameSampler = samplerFactory(uri).also {
            if (request.indexedRefinement) it.enableIndexedRefinement()
            it.bindDecodeRoi(roi)
        }

        suspend fun emitCore(event: CoreActivityEvent) {
            try {
                onCoreActivity(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Diagnostic telemetry must never change scan decisions or timestamps.
            }
        }

        samplerFactory(request.sourceUri).also { if (request.indexedRefinement) it.enableIndexedRefinement() }.use { sampler ->
            recognizerFactory().use { recognizer ->
                val metadata = sampler.metadata
                require(metadata.durationMs > 0L) { "Video duration is unavailable" }
                require(metadata.encodedWidth > 0 && metadata.encodedHeight > 0) { "Video dimensions are unavailable" }
                require(metadata.rotationDegrees in setOf(0, 90, 180, 270)) { "Unsupported rotation" }
                sampler.bindDecodeRoi(roi)

                val primaryLane = RecognitionLane(
                    sampler = sampler,
                    recognizer = recognizer,
                    targetFrameWidthPx = request.targetFrameWidthPx,
                    owned = false
                )

                suspend fun recognizeWithLane(
                    lane: RecognitionLane,
                    timeMs: Long,
                    exactPresentationTime: Boolean,
                    aggressive: Boolean,
                    prefetchedFrame: FrameSample? = null
                ): DigitEvidence {
                    currentCoroutineContext().ensureActive()
                    val safeTime = timeMs.coerceIn(0L, metadata.durationMs)
                    val cache = if (exactPresentationTime) lane.exactCache else lane.coarseCache
                    val cached = cache[safeTime]
                    val cacheHit = cached != null && if (exactPresentationTime) {
                        cached.parsedNumber != null || !aggressive
                    } else {
                        coarseCacheHits(
                            parsedNumber = cached.parsedNumber,
                            aggressive = aggressive,
                            aggressiveSatisfied = safeTime in lane.aggressiveSatisfied
                        )
                    }
                    if (cacheHit) {
                        val cachedEvidence = cached ?: error("cache hit without cached evidence")
                        if (!exactPresentationTime && aggressive) lane.aggressiveSatisfied += safeTime
                        prefetchedFrame?.close()
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.OCR,
                                "cache-hit",
                                "reusing ${cachedEvidence.status} value=${cachedEvidence.parsedNumber ?: "none"}",
                                requestedTimeMs = safeTime,
                                actualFramePtsMs = cachedEvidence.actualFramePtsMs
                            )
                        )
                        count("timestampCacheHits")
                        return cachedEvidence
                    }

                    emitCore(
                        CoreActivityEvent(
                            CoreActivityStage.FRAME_FETCH,
                            "request",
                            "targetWidth=${lane.targetFrameWidthPx}px exactPts=$exactPresentationTime",
                            requestedTimeMs = safeTime
                        )
                    )
                    val fetchedFrame = if (prefetchedFrame != null) {
                        prefetchedFrame
                    } else {
                        val decodeStarted=now()
                        count(if(exactPresentationTime) "exactFrameRequests" else "coarseFrameRequests")
                        try {
                            lane.sampler.frameAt(
                                safeTime,
                                lane.targetFrameWidthPx,
                                exactPresentationTime,
                                keyframeOnly = request.useKeyframeCoarseSeeking && !exactPresentationTime
                            )
                        } finally {
                            count("frameFetchWorkMs", now() - decodeStarted)
                            (lane.sampler as? MediaRetrieverFrameSampler)
                                ?.consumeCodecDiagnosticMetrics()
                                ?.forEach { (key, value) -> count(key, value) }
                        }
                    }
                    val frame = fetchedFrame ?: return DigitEvidence(
                            requestedTimeMs = safeTime,
                            actualFramePtsMs = null,
                            parsedNumber = null,
                            rawText = "",
                            confidence = 0f,
                            branch = "none",
                            status = DigitRecognitionStatus.INVALID_FRAME,
                            elapsedMs = 0L
                        ).also {
                            emitCore(
                                CoreActivityEvent(
                                    CoreActivityStage.FRAME_FETCH,
                                    "missing",
                                    "decoder returned no frame",
                                    requestedTimeMs = safeTime
                                )
                            )
                            count("missingFrames")
                            cache[safeTime] = it
                            if (!exactPresentationTime && aggressive) lane.aggressiveSatisfied += safeTime
                        }
                    if (prefetchedFrame == null) {
                        count(if(frame.provider=="mediaCodec") "mediaCodecFrames" else "retrieverFrames")
                        if(frame.codecAttempted) count("mediaCodecAttempts")
                        if(frame.codecAttempted && frame.provider!="mediaCodec") count("mediaCodecFallbackFrames")
                        decodedFrames.incrementAndGet()
                    }
                    emitCore(
                        CoreActivityEvent(
                            CoreActivityStage.FRAME_FETCH,
                            "decoded",
                            "frame=${frame.bitmap.width}x${frame.bitmap.height}",
                            requestedTimeMs = safeTime,
                            actualFramePtsMs = frame.presentationTimeMs
                        )
                    )
                    try {
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.PREPROCESS,
                                "crop-roi",
                            "roi=${roi.xFraction},${roi.yFraction},${roi.widthFraction},${roi.heightFraction} alreadyApplied=${frame.roiAlreadyApplied}",
                                requestedTimeMs = safeTime,
                                actualFramePtsMs = frame.presentationTimeMs
                            )
                        )
                        val cropStarted = now()
                        val cropped = if (frame.roiAlreadyApplied) frame.bitmap else crop(frame.bitmap, roi)
                        if (!frame.roiAlreadyApplied) count("cropWorkMs", now() - cropStarted)
                        try {
                            val shape = if (reusePixels && !exactPresentationTime) coarseOverlays.shape(cropped) else null
                            if (reusePixels && lane.allowPixelReuse) {
                                val samePixels = lane.pixels.match(cropped, aggressive)
                                val previous = samePixels ?: coarseOverlays.match(shape)

                                if (previous != null) {
                                    reusedCrops.incrementAndGet()
                                    return previous.copy(
                                        requestedTimeMs = safeTime,
                                        actualFramePtsMs = frame.presentationTimeMs.takeIf { exactPresentationTime },
                                        branch = if (samePixels != null) "identical-roi" else "confirmed-coarse-overlay",
                                        elapsedMs = 0,
                                        exactCodecPts = exactPresentationTime && frame.provider == "mediaCodec"
                                    ).also {
                                        cache[safeTime] = it
                                        if (!exactPresentationTime && aggressive) lane.aggressiveSatisfied += safeTime
                                    }
                                }
                            }
                            val prepareStarted=now()
                            val prepared = prepareForOcr(cropped)
                            count("preprocessWorkMs",now()-prepareStarted)
                            try {
                                var currentCoarseThumb: IntArray? = null
                                if (!exactPresentationTime) {
                                    val pixelCount = prepared.width * prepared.height
                                    if (lane.coarsePixelBuffer.size != pixelCount) {
                                        lane.coarsePixelBuffer = IntArray(pixelCount)
                                    }
                                    prepared.getPixels(
                                        lane.coarsePixelBuffer,
                                        0,
                                        prepared.width,
                                        0,
                                        0,
                                        prepared.width,
                                        prepared.height
                                    )
                                    currentCoarseThumb = coarseLumaThumb(
                                        lane.coarsePixelBuffer,
                                        prepared.width,
                                        prepared.height
                                    )
                                    if (lane.lastCoarseWidth != prepared.width || lane.lastCoarseHeight != prepared.height) {
                                        lane.lastCoarseThumb = null
                                        lane.lastCoarseEvidence = null
                                    }
                                    val previousEvidence = lane.lastCoarseEvidence
                                    val previousCanGate = previousEvidence?.status?.let { status ->
                                        status != DigitRecognitionStatus.TIMEOUT &&
                                            status != DigitRecognitionStatus.OCR_FAILURE &&
                                            status != DigitRecognitionStatus.INVALID_FRAME
                                    } == true
                                    val previousThumb = lane.lastCoarseThumb
                                    if (previousCanGate && preOcrShouldSkip(previousThumb, currentCoarseThumb, false)) {
                                        count("preOcrGateSkips")
                                        if (aggressive) lane.aggressiveSatisfied += safeTime
                                        return previousEvidence!!.copy(
                                            requestedTimeMs = safeTime,
                                            actualFramePtsMs = frame.presentationTimeMs,
                                            elapsedMs = 0L,
                                            exactCodecPts = exactPresentationTime && frame.provider == "mediaCodec"
                                        ).also { cache[safeTime] = it }
                                    }
                                }
                                emitCore(
                                    CoreActivityEvent(
                                        CoreActivityStage.PREPROCESS,
                                        "ocr-ready",
                                        "crop=${cropped.width}x${cropped.height} input=${prepared.width}x${prepared.height}",
                                        requestedTimeMs = safeTime,
                                        actualFramePtsMs = frame.presentationTimeMs
                                    )
                                )
                                emitCore(
                                    CoreActivityEvent(
                                        CoreActivityStage.OCR,
                                        "infer",
                                        "aggressive=$aggressive",
                                        requestedTimeMs = safeTime,
                                        actualFramePtsMs = frame.presentationTimeMs
                                    )
                                )
                                val recognition = trackOcrRequest(
                                    readInferenceCount = { lane.recognizer.inferenceCount },
                                    addInferenceCount = { ocrInferences.addAndGet(it) },
                                    nowMs = ::now,
                                    count = ::count
                                ) {
                                    try {
                                        lane.recognizer.recognize(prepared, aggressive)
                                    } finally {
                                        (lane.recognizer as? MlKitDigitRecognizer)?.awaitIdle()
                                    }
                                }
                                emitCore(
                                    CoreActivityEvent(
                                        CoreActivityStage.OCR,
                                        "result",
                                        "status=${recognition.status} value=${recognition.value ?: "none"} branch=${recognition.branch} elapsed=${recognition.elapsedMs}ms",
                                        requestedTimeMs = safeTime,
                                        actualFramePtsMs = frame.presentationTimeMs
                                    )
                                )
                                val digitEvidence = DigitEvidence(
                                    requestedTimeMs = safeTime,
                                    actualFramePtsMs = frame.presentationTimeMs.takeIf { exactPresentationTime },
                                    parsedNumber = recognition.value,
                                    rawText = recognition.rawText.take(80),
                                    confidence = recognition.confidence,
                                    branch = recognition.branch,
                                    status = recognition.status,
                                    elapsedMs = recognition.elapsedMs,
                                    topologyDecision = recognition.topologyDecision?.name,
                                    exactCodecPts = exactPresentationTime && frame.provider == "mediaCodec"
                                )
                                if (!exactPresentationTime && currentCoarseThumb != null) {
                                    lane.lastCoarseThumb = currentCoarseThumb
                                    lane.lastCoarseEvidence = digitEvidence
                                    lane.lastCoarseWidth = prepared.width
                                    lane.lastCoarseHeight = prepared.height
                                }
                                return digitEvidence.also {
                                    if (!exactPresentationTime || exactProbeCacheable(it.status)) {
                                        cache[safeTime] = it
                                        if (!exactPresentationTime && aggressive) lane.aggressiveSatisfied += safeTime
                                    }
                                    if (reusePixels && lane.allowPixelReuse) {
                                        lane.pixels.remember(it)
                                        coarseOverlays.observe(shape, it)
                                    }
                                }
                            } finally {
                                if (prepared !== cropped && !prepared.isRecycled) prepared.recycle()
                            }
                        } finally {
                            if (cropped !== frame.bitmap && !cropped.isRecycled) cropped.recycle()
                        }
                    } finally {
                        frame.close()
                    }
                }

                suspend fun recognizeAt(timeMs: Long, exactPresentationTime: Boolean, aggressive: Boolean): DigitEvidence =
                    recognizeWithLane(primaryLane, timeMs, exactPresentationTime, aggressive)

                onProgress(DetectionProgress("preflight", "Opening video and warming bundled OCR", 2))
                recognizeAt(0L, exactPresentationTime = false, aggressive = true)

                suspend fun sampleCheckpoints(
                    intervalMs: Long,
                    progressStart: Int,
                    progressSpan: Int,
                    label: String,
                    lane: RecognitionLane = primaryLane
                ): List<StatePoint> {
                    val coarseStarted=now()
                    val times = generateCheckpointTimestamps(metadata.durationMs, intervalMs)
                    count("coarsePasses")
                    count("coarseScheduledSamples",times.size.toLong())
                    if (times.isEmpty()) return emptyList()
                    val laneCount = laneCountForCheckpoints(times.size, request.maxParallelRefinements)
                    val lanes = ArrayList<RecognitionLane>(laneCount).apply {
                        add(lane)
                        repeat(laneCount - 1) {
                            add(
                                RecognitionLane(
                                    sampler = newBoundSampler(request.sourceUri),
                                    recognizer = recognizerFactory(),
                                    targetFrameWidthPx = lane.targetFrameWidthPx
                                )
                            )
                        }
                    }
                    val completed = AtomicInteger(0)
                    return try {
                        val ordered = coroutineScope {
                            lanes.mapIndexed { laneIndex, workerLane ->
                                async(Dispatchers.Default) {
                                    times.withIndex()
                                        .filter { it.index % laneCount == laneIndex }
                                        .map { indexed ->
                                            currentCoroutineContext().ensureActive()
                                            val evidence = recognizeWithLane(
                                                workerLane,
                                                indexed.value,
                                                exactPresentationTime = false,
                                                aggressive = true
                                            )
                                            val done = completed.incrementAndGet()
                                            onProgress(
                                                DetectionProgress(
                                                    "coarse_scan",
                                                    "$label $done/${times.size} at ${formatTimestampMs(indexed.value)}: ${evidence.parsedNumber ?: "none"}",
                                                    (progressStart + done * progressSpan / times.size).coerceIn(0, 98)
                                                )
                                            )
                                            indexed.index to StatePoint(indexed.value, evidence.parsedNumber, evidence)
                                        }
                                }
                            }.awaitAll().flatten().sortedBy { it.first }.map { it.second }
                        }
                        lanes.filter { it !== lane }.forEach { extra -> lane.coarseCache.putAll(extra.coarseCache) }
                        ordered
                    } finally {
                        lanes.filter { it !== lane }.forEach(RecognitionLane::close)
                        count("coarseWallMs",now()-coarseStarted)
                    }
                }

                suspend fun refineAll(
                    brackets: List<TransitionBracket>,
                    progressStart: Int,
                    progressSpan: Int,
                    baseLane: RecognitionLane = primaryLane
                ): Pair<List<TransitionMark>, List<TransitionBracket>> {
                    val refinementStarted=now()
                    count("refinementPasses")
                    count("refinementScheduledBrackets",brackets.size.toLong())
                    val confirmed = ArrayList<TransitionMark>()
                    val failed = ArrayList<TransitionBracket>()

                    suspend fun refineOne(index: Int, bracket: TransitionBracket, lane: RecognitionLane): TransitionMark? {
                        currentCoroutineContext().ensureActive()
                        val percent = progressStart +
                            ((index + 1) * progressSpan / brackets.size.coerceAtLeast(1))
                        onProgress(
                            DetectionProgress(
                                "refining",
                                "Refining ${bracket.fromNumber ?: "none"} -> ${bracket.toNumber} (${index + 1}/${brackets.size})",
                                percent.coerceIn(0, 98)
                            )
                        )
                        return refineBracket(
                            bracket = bracket,
                            sampler = lane.sampler,
                            durationMs = metadata.durationMs,
                            recognize = { timeMs, exact, aggressive, prefetched ->
                                recognizeWithLane(lane, timeMs, exact, aggressive, prefetched)
                            },
                            endpointProofReads = { stamps ->
                                val sourceSampler = lane.sampler as? MediaRetrieverFrameSampler
                                if (sourceSampler == null) emptyMap() else {
                                    sourceSampler.newEndpointProofSampler().use { proofSampler ->
                                        recognizerFactory().use { proofRecognizer ->
                                            val proofLane = RecognitionLane(
                                                proofSampler, proofRecognizer, lane.targetFrameWidthPx,
                                                allowPixelReuse = false, owned = false
                                            )
                                            stamps.associateWith { time -> recognizeWithLane(proofLane, time, true, true) }
                                        }
                                    }
                                }
                            },
                            emitCore = ::emitCore,
                            countMetric = ::count,
                            countDecodedFrame = { decodedFrames.incrementAndGet(); Unit },
                            groupedConfirmation = reusePixels,
                            targetFrameWidthPx = lane.targetFrameWidthPx,
                            candidateIndex = index + 1,
                            candidateCount = brackets.size
                        )
                    }

                    if (brackets.isEmpty()) return confirmed to failed
                    val laneCount = laneCountForBrackets(brackets.size, request.maxParallelRefinements)
                    val lanes = ArrayList<RecognitionLane>(laneCount).apply {
                        add(baseLane)
                        repeat(laneCount - 1) {
                            add(
                                RecognitionLane(
                                    sampler = newBoundSampler(request.sourceUri),
                                    recognizer = recognizerFactory(),
                                    targetFrameWidthPx = baseLane.targetFrameWidthPx
                                )
                            )
                        }
                    }
                    if (laneCount > 1) {
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.PTS_CONFIRMATION,
                                "parallel-refinement",
                                "$laneCount independent decoder/OCR lanes"
                            )
                        )
                    }
                    val outcomes = try {
                        coroutineScope {
                            lanes.mapIndexed { laneIndex, lane ->
                                async(Dispatchers.Default) {
                                    brackets.withIndex()
                                        .filter { it.index % laneCount == laneIndex }
                                        .map { indexed -> indexed.index to refineOne(indexed.index, indexed.value, lane) }
                                }
                            }.awaitAll().flatten().sortedBy { it.first }
                        }
                    } finally {
                        lanes.filter { it !== baseLane }.forEach(RecognitionLane::close)
                        count("refinementWallMs",now()-refinementStarted)
                    }
                    outcomes.forEach { (index, mark) ->
                        val bracket = brackets[index]
                        if (mark == null) {
                            failed += bracket
                        } else if (confirmed.none {
                                it.fromNumber == mark.fromNumber && it.toNumber == mark.toNumber &&
                                    abs(it.eventBoundaryMs - mark.eventBoundaryMs) <= 1_000L
                            }) {
                            confirmed += mark
                        }
                    }
                    return confirmed to failed
                }

                suspend fun standardFastFallback(reason: String): Triple<List<StatePoint>, List<TransitionBracket>, List<TransitionMark>> {
                    val fallbackStarted=now()
                    count("fullFallbackPasses")
                    warnings += if (turbo45) "Turbo 45s fell back to the proven 30-second scan: $reason"
                        else "Monotonic turbo fell back to the proven 30-second scan: $reason"
                    emitCore(
                        CoreActivityEvent(
                            CoreActivityStage.MONOTONIC_PLANNING,
                            "fallback",
                            reason
                        )
                    )
                    onProgress(DetectionProgress("coarse_scan", "30-second safety fallback: $reason", 81))
                    val fallbackLane = RecognitionLane(
                        sampler = newBoundSampler(request.sourceUri),
                        recognizer = recognizerFactory(),
                        targetFrameWidthPx = request.fallbackFrameWidthPx
                    )
                    return try {
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.MONOTONIC_PLANNING,
                                "fallback-full-resolution",
                                "fresh ${request.fallbackFrameWidthPx}px decoder/OCR lane"
                            )
                        )
                        val fallbackTimeline = despikeStatePoints(
                            sampleCheckpoints(
                                ScanProfile.FAST.checkpointIntervalMs,
                                progressStart = 81,
                                progressSpan = 9,
                                label = "Fallback checkpoint",
                                lane = fallbackLane
                            )
                        )
                        val fallbackBrackets = buildTransitionBrackets(fallbackTimeline)
                        if (fallbackBrackets.any { it.fromNumber != null && it.toNumber != it.fromNumber + 1 }) {
                            warnings += "One or more fallback coarse states were non-sequential; inspect those rows before integration."
                        }
                        val (fallbackMarks, failedFallback) = refineAll(
                            fallbackBrackets,
                            progressStart = 91,
                            progressSpan = 7,
                            baseLane = fallbackLane
                        )
                        failedFallback.forEach { bracket ->
                            warnings += "Could not persistently confirm ${bracket.fromNumber ?: "none"} -> ${bracket.toNumber} in ${formatTimestampMs(bracket.startMs)}..${formatTimestampMs(bracket.endMs)}"
                        }
                        Triple(fallbackTimeline, fallbackBrackets, fallbackMarks)
                    } finally {
                        fallbackLane.close()
                        count("fullFallbackWallMs",now()-fallbackStarted)
                    }
                }

                val finalTimeline: List<StatePoint>
                val finalBrackets: List<TransitionBracket>
                val marks: List<TransitionMark>

                if (request.profile == ScanProfile.MONOTONIC_3_MIN || request.profile == ScanProfile.QUICK_5_MIN) {
                    val macroTimeline = sampleCheckpoints(
                        request.profile.checkpointIntervalMs,
                        progressStart = 5,
                        progressSpan = 40,
                        label = "Monotonic checkpoint"
                    )
                    var adaptiveProbeOrdinal = 0
                    val plan = planMonotonicTimeline(macroTimeline) { timeMs ->
                        adaptiveProbeOrdinal++
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.MONOTONIC_PLANNING,
                                "probe",
                                "adaptive probe $adaptiveProbeOrdinal at ${formatTimestampMs(timeMs)}",
                                requestedTimeMs = timeMs
                            )
                        )
                        onProgress(
                            DetectionProgress(
                                "coarse_scan",
                                "Adaptive monotonic probe $adaptiveProbeOrdinal at ${formatTimestampMs(timeMs)}",
                                (45 + adaptiveProbeOrdinal.coerceAtMost(14)).coerceAtMost(59)
                            )
                        )
                        val evidence = recognizeAt(timeMs, exactPresentationTime = false, aggressive = true)
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.MONOTONIC_PLANNING,
                                "observed",
                                "adaptive probe $adaptiveProbeOrdinal value=${evidence.parsedNumber ?: "none"}",
                                requestedTimeMs = timeMs
                            )
                        )
                        StatePoint(timeMs, evidence.parsedNumber, evidence)
                    }

                    when (plan) {
                        is MonotonicTimelinePlan.Fallback -> {
                            val fallback = standardFastFallback(plan.reason)
                            finalTimeline = fallback.first
                            finalBrackets = fallback.second
                            marks = fallback.third
                        }
                        is MonotonicTimelinePlan.Success -> {
                            val monotonicTimeline = plan.points
                            val monotonicBrackets = buildTransitionBrackets(monotonicTimeline)
                            val (monotonicMarks, failedMonotonic) = refineAll(
                                monotonicBrackets,
                                progressStart = 60,
                                progressSpan = 20
                            )
                            val violation = failedMonotonic.firstOrNull()?.let { bracket ->
                                "persistent refinement failed for ${bracket.fromNumber ?: "none"}->${bracket.toNumber}"
                            } ?: monotonicRefinementViolation(monotonicBrackets, monotonicMarks)
                            if (violation != null) {
                                val fallback = standardFastFallback(violation)
                                finalTimeline = fallback.first
                                finalBrackets = fallback.second
                                marks = fallback.third
                            } else {
                                emitCore(
                                    CoreActivityEvent(
                                        CoreActivityStage.MONOTONIC_PLANNING,
                                        "accepted",
                                        "${plan.adaptiveProbeCount} adaptive probes confirmed ${monotonicMarks.size} transitions"
                                    )
                                )
                                finalTimeline = monotonicTimeline
                                finalBrackets = monotonicBrackets
                                marks = monotonicMarks
                            }
                        }
                    }
                } else {
                    val coarse = sampleCheckpoints(
                        request.profile.checkpointIntervalMs,
                        progressStart = 5,
                        progressSpan = 60,
                        label = if (turbo45) "Turbo checkpoint" else "Checkpoint"
                    )
                    val timeline = despikeStatePoints(coarse)
                    val brackets = buildTransitionBrackets(timeline)
                    val nonSequential = brackets.any { it.fromNumber != null && it.toNumber != it.fromNumber + 1 }
                    if (nonSequential) {
                        warnings += "One or more coarse states were non-sequential; inspect those rows before integration."
                    }
                    // The whole Turbo refinement is discarded for a non-sequential coarse
                    // timeline. Exact work here does not seed the fresh full-resolution
                    // fallback lane or its coarse overlay cache. Keep that fallback intact.
                    val skippedPreFallbackRefinement = shouldSkipTurboPreFallbackRefinement(request.profile, nonSequential)
                    val (standardMarks, failedStandard) = if (skippedPreFallbackRefinement) {
                        currentCoroutineContext().ensureActive()
                        count("turboPreFallbackRefinementShortCircuits")
                        count("turboPreFallbackBracketsSkipped", brackets.size.toLong())
                        emptyList<TransitionMark>() to emptyList<TransitionBracket>()
                    } else {
                        refineAll(brackets, progressStart = 65, progressSpan = 33)
                    }
                    val (retryMarks, unresolved) = if (request.retryFailedBracketsWithExact && failedStandard.isNotEmpty()) {
                        RecognitionLane(newBoundSampler(request.sourceUri), recognizerFactory(), request.fallbackFrameWidthPx).use { retryLane ->
                            refineAll(failedStandard, 96, 2, retryLane)
                        }
                    } else emptyList<TransitionMark>() to failedStandard
                    unresolved.forEach { bracket ->
                        warnings += "Could not persistently confirm ${bracket.fromNumber ?: "none"} -> ${bracket.toNumber} in ${formatTimestampMs(bracket.startMs)}..${formatTimestampMs(bracket.endMs)}"
                    }
                    val detected = standardMarks + retryMarks
                    val suspicious = when {
                        nonSequential -> "non-sequential checkpoint numbers"
                        unresolved.isNotEmpty() -> "unresolved transitions"
                        detected.isEmpty() -> "no confirmed transitions"
                        coarse.count { it.value != null } * 2 < coarse.size -> "too few readable checkpoints"
                        else -> null
                    }
                    if (turbo45 && suspicious != null) {
                        val shadowCandidates = ArrayList<TurboShadowCandidate>(TURBO_SHADOW_CANDIDATE_LIMIT + 1)
                        // Bound both the candidates retained and the number of coarse brackets inspected.
                        val bracketInspectionLimit = 512
                        var unresolvedCandidateCount = 0L
                        for (bracket in unresolved) {
                            if (shadowCandidates.size > TURBO_SHADOW_CANDIDATE_LIMIT) break
                            shadowCandidates += TurboShadowCandidate(bracket.startMs, bracket.endMs, TurboShadowReason.UNRESOLVED)
                            unresolvedCandidateCount++
                        }
                        var nonSequentialCandidateCount = 0L
                        for (index in 0 until minOf(brackets.size, bracketInspectionLimit)) {
                            if (shadowCandidates.size > TURBO_SHADOW_CANDIDATE_LIMIT) break
                            val bracket = brackets[index]
                            if (bracket.fromNumber != null && bracket.toNumber != bracket.fromNumber + 1) {
                                shadowCandidates += TurboShadowCandidate(bracket.startMs, bracket.endMs, TurboShadowReason.NON_SEQUENTIAL)
                                nonSequentialCandidateCount++
                            }
                        }
                        val tooFewReadable = coarse.count { it.value != null } * 2 < coarse.size
                        val shadowCoverage = summarizeTurboShadowCoverage(
                            candidates = shadowCandidates,
                            durationMs = metadata.durationMs,
                            insufficientEvidence = skippedPreFallbackRefinement || detected.isEmpty() || tooFewReadable || brackets.size > bracketInspectionLimit
                        )
                        count("turboShadowCandidateCount", shadowCoverage.candidateCount.toLong())
                        count("turboShadowUnresolvedRetained", minOf(unresolvedCandidateCount, TURBO_SHADOW_CANDIDATE_LIMIT.toLong()))
                        count("turboShadowNonSequentialRetained", minOf(nonSequentialCandidateCount,
                            TURBO_SHADOW_CANDIDATE_LIMIT.toLong() - minOf(unresolvedCandidateCount, TURBO_SHADOW_CANDIDATE_LIMIT.toLong())))
                        count("turboShadowWindowCount", shadowCoverage.windowCount.toLong())
                        count("turboShadowCoveredMs", shadowCoverage.coveredMs)
                        count("turboShadowIncomplete", if (shadowCoverage.incomplete) 1L else 0L)
                        count("turboShadowPreFallbackExactRequests", telemetry["exactFrameRequests"]?.get() ?: 0L)
                        count("turboShadowPreFallbackTimestampCacheHits", telemetry["timestampCacheHits"]?.get() ?: 0L)
                        count("turboShadowRetryBrackets", if (request.retryFailedBracketsWithExact) failedStandard.size.toLong() else 0L)
                        val fallback = standardFastFallback(suspicious)
                        finalTimeline = fallback.first
                        finalBrackets = fallback.second
                        marks = fallback.third
                    } else {
                        finalTimeline = timeline
                        finalBrackets = brackets
                        marks = detected
                    }
                }

                val wallMs = android.os.SystemClock.elapsedRealtime() - started
                val metrics = ScanMetrics(
                    scannerVersion = SCANNER_VERSION,
                    wallClockMs = wallMs,
                    checkpointCount = finalTimeline.size,
                    decodedFrameCount = decodedFrames.get(),
                    ocrInferenceCount = ocrInferences.get(),
                    candidateCount = finalBrackets.size,
                    confirmedTransitionCount = marks.size,
                    videoToWallSpeed = if (wallMs > 0L) metadata.durationMs.toFloat() / wallMs else 0f,
                    reusedRoiCount = reusedCrops.get(),
                    diagnosticMetrics = telemetry.mapValues { it.value.get() }
                )
                onProgress(DetectionProgress("completed", "Found ${marks.size} transitions", 100))
                return TransitionDetectionResult(
                    sourceUri = request.sourceUri.toString(),
                    videoDurationMs = metadata.durationMs,
                    roi = roi,
                    profile = request.profile,
                    transitions = marks.sortedBy { it.eventBoundaryMs },
                    checkpoints = finalTimeline,
                    metrics = metrics,
                    warnings = warnings,
                    ptsIndex = (sampler as? MediaRetrieverFrameSampler)?.currentPtsIndex()
                )
            }
        }
    }

    private suspend fun refineBracket(
        bracket: TransitionBracket,
        sampler: FrameSampler,
        durationMs: Long,
        recognize: suspend (Long, Boolean, Boolean, FrameSample?) -> DigitEvidence,
        targetFrameWidthPx: Int,
        endpointProofReads: suspend (List<Long>) -> Map<Long, DigitEvidence>,
        emitCore: suspend (CoreActivityEvent) -> Unit,
        countMetric: (String, Long) -> Unit,
        countDecodedFrame: () -> Unit,
        groupedConfirmation: Boolean,
        candidateIndex: Int,
        candidateCount: Int
    ): TransitionMark? {
        emitCore(
            CoreActivityEvent(
                CoreActivityStage.PTS_ENUMERATION,
                "candidate-start",
                "candidate=$candidateIndex/$candidateCount ${bracket.fromNumber ?: "none"}->${bracket.toNumber} range=${formatTimestampMs(bracket.startMs)}..${formatTimestampMs(bracket.endMs)}",
                requestedTimeMs = bracket.startMs
            )
        )
        val enumerationEndMs = if (bracket.startMs == bracket.endMs) {
            (bracket.endMs + FIRST_STATE_CONFIRMATION_WINDOW_MS)
                .coerceAtMost(durationMs)
        } else {
            bracket.endMs
        }
        var sampleTimes = sampler.presentationTimesBetween(bracket.startMs, enumerationEndMs)
            .also {
                (sampler as? MediaRetrieverFrameSampler)
                    ?.consumeCodecDiagnosticMetrics()
                    ?.forEach { (key, value) -> countMetric(key, value) }
            }
            .filter { it in bracket.startMs..enumerationEndMs }
            .distinct()
            .sorted()
        emitCore(
            CoreActivityEvent(
                CoreActivityStage.PTS_ENUMERATION,
                "samples",
                "candidate=$candidateIndex/$candidateCount extractorPts=${sampleTimes.size}",
                requestedTimeMs = bracket.startMs
            )
        )
        val hasRealPresentationTimes = sampleTimes.isNotEmpty()
        if (sampleTimes.isEmpty()) {
            sampleTimes = generateFallbackTimes(bracket.startMs, bracket.endMs, durationMs)
            emitCore(
                CoreActivityEvent(
                    CoreActivityStage.PTS_ENUMERATION,
                    "fallback-grid",
                    "candidate=$candidateIndex/$candidateCount samples=${sampleTimes.size}",
                    requestedTimeMs = bracket.startMs
                )
            )
        }
        if (sampleTimes.isEmpty()) return null
        if (!hasIndependentBoundaryConfirmationSamples(bracket, sampleTimes.size)) return null

        val observed = LinkedHashMap<Long, DigitEvidence>()
        val prefetchedFrames = LinkedHashMap<Long, FrameSample>()
        val boundaryProbes = BoundaryProbeMemo<Long>(bracket.toNumber)
        var endpointConfirmation: Boolean? = null
        suspend fun valueAt(index: Int): BoundaryRead? {
            val time = sampleTimes[index]
            return boundaryProbes.probe(time) { attempt ->
                currentCoroutineContext().ensureActive()
                emitCore(
                    CoreActivityEvent(
                        CoreActivityStage.PTS_CONFIRMATION,
                        "sample",
                        "candidate=$candidateIndex/$candidateCount index=$index/${sampleTimes.lastIndex} attempt=$attempt",
                        requestedTimeMs = time,
                        actualFramePtsMs = time
                    )
                )
                val supplied = if (attempt == 0) prefetchedFrames.remove(time) else null
                val evidence = recognize(time, true, true, supplied)
                if (exactProbeCacheable(evidence.status)) observed[time] = evidence
                emitCore(
                    CoreActivityEvent(
                        CoreActivityStage.PTS_CONFIRMATION,
                        "observed",
                        "candidate=$candidateIndex/$candidateCount index=$index value=${evidence.parsedNumber ?: "none"} status=${evidence.status} attempt=$attempt",
                        requestedTimeMs = time,
                        actualFramePtsMs = evidence.actualFramePtsMs ?: time
                    )
                )
                evidence.status to evidence.parsedNumber
            }
        }

        try {
            val boundaryIndex = locateRefinedBoundary(
                sampleCount = sampleTimes.size,
                sourceLastIndex = sampleTimes.lastIndex,
                groupNegativeProbes = groupedConfirmation,
                binaryShouldContinue = { low, high ->
                    refinementBinaryShouldContinue(low, high, sampleTimes)
                },
                confirmationRanges = ::persistentConfirmationRanges,
                probe = { index -> valueAt(index) },
                beforeBinaryRead = { middle, low, high, coarse ->
                    if (coarse) {
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.BINARY_SEARCH,
                                "probe",
                                "candidate=$candidateIndex/$candidateCount low=$low mid=$middle high=$high target=${bracket.toNumber}",
                                requestedTimeMs = sampleTimes[middle],
                                actualFramePtsMs = sampleTimes[middle]
                            )
                        )
                    }
                    if (!observed.containsKey(sampleTimes[middle])) countMetric("refinementBinaryProbes", 1L)
                },
                betweenPasses = { low, high ->
                    val fillRange = forwardFillRange(low, high, sampleTimes.lastIndex)
                    if (prefetchForwardFill(sampleTimes, fillRange)) for (index in fillRange) {
                        val time = sampleTimes[index]
                        if (observed.containsKey(time) || prefetchedFrames.containsKey(time)) continue
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.FRAME_FETCH,
                                "forward-fill",
                                "candidate=$candidateIndex/$candidateCount index=$index/${sampleTimes.lastIndex}",
                                requestedTimeMs = time
                            )
                        )
                        val decodeStarted = android.os.SystemClock.elapsedRealtime()
                        countMetric("exactFrameRequests", 1L)
                        val frame = try {
                            sampler.frameAt(time, targetFrameWidthPx, exactPresentationTime = true)
                        } finally {
                            countMetric("frameFetchWorkMs", android.os.SystemClock.elapsedRealtime() - decodeStarted)
                            (sampler as? MediaRetrieverFrameSampler)
                                ?.consumeCodecDiagnosticMetrics()
                                ?.forEach { (key, value) -> countMetric(key, value) }
                        }
                        if (frame != null) {
                            prefetchedFrames[time] = frame
                            countMetric("refinementForwardFills", 1L)
                            countMetric(if(frame.provider == "mediaCodec") "mediaCodecFrames" else "retrieverFrames", 1L)
                            if (frame.codecAttempted) countMetric("mediaCodecAttempts", 1L)
                            if (frame.codecAttempted && frame.provider != "mediaCodec") countMetric("mediaCodecFallbackFrames", 1L)
                            countDecodedFrame()
                        }
                    }
                },
                confirmBracketEndpoint = confirm@{ index ->
                    endpointConfirmation?.let { return@confirm it }
                    val endpoint = sampleTimes[index]
                    val exactEndpoint = observed[endpoint]
                    val endpointEvidence = if (hasRealPresentationTimes &&
                        exactEndpoint?.actualFramePtsMs == endpoint && exactEndpoint?.exactCodecPts == true
                    ) try {
                        countMetric("endpointProofAttempts", 1L)
                        sampler.bracketEndpointEvidence(endpoint)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: RuntimeException) {
                        null
                    } else null
                    if (endpointEvidence == null || endpointEvidence.nextPtsMs.size < 2) {
                        countMetric("endpointProofUnavailable", 1L)
                    }
                    val accepted = try {
                        val stamps = endpointEvidence?.nextPtsMs.orEmpty()
                        val proof = if (stamps.size == 2) endpointProofReads(stamps) else emptyMap()
                        confirmsBracketEndpoint(endpoint, endpointEvidence) { time ->
                            val evidence = proof[time]
                            if (evidence != null && evidence.actualFramePtsMs == time && evidence.exactCodecPts &&
                                evidence.status == DigitRecognitionStatus.PARSED &&
                                evidence.parsedNumber != null && evidence.confidence >= 0.85f
                            ) classifyBoundaryRead(evidence.status, evidence.parsedNumber, bracket.toNumber)
                            else null
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        countMetric("endpointProofUnavailable", 1L)
                        true
                    }
                    if (!accepted) countMetric("endpointProofRejected", 1L)
                    endpointConfirmation = accepted
                    accepted
                },
                beforeConfirmationProbe = { index, range ->
                    emitCore(
                        CoreActivityEvent(
                            CoreActivityStage.PTS_CONFIRMATION,
                            "neighborhood",
                            "candidate=$candidateIndex/$candidateCount index=$index range=$range",
                            requestedTimeMs = sampleTimes[index],
                            actualFramePtsMs = sampleTimes[index]
                        )
                    )
                }
            ) ?: return null
            val boundaryMs = sampleTimes[boundaryIndex]
            if (boundaryMs !in bracket.startMs..bracket.endMs) return null
            val actualBoundaryPtsMs = observed[boundaryMs]?.actualFramePtsMs ?: return null
            if (actualBoundaryPtsMs !in bracket.startMs..bracket.endMs) return null
            emitCore(
                CoreActivityEvent(
                    CoreActivityStage.PTS_CONFIRMATION,
                    "boundary",
                    "candidate=$candidateIndex/$candidateCount confirmed ${bracket.fromNumber ?: "none"}->${bracket.toNumber}",
                    requestedTimeMs = boundaryMs,
                    actualFramePtsMs = boundaryMs
                )
            )
            val targetEvidence = observed.values.filter {
                it.parsedNumber == bracket.toNumber && it.requestedTimeMs in boundaryMs..(boundaryMs + 1_000L)
            }
            val confidence = targetEvidence.map { it.confidence }.average().takeIf { !it.isNaN() }
                ?.toFloat()?.coerceIn(0.35f, 1f) ?: 0.5f
            val compactEvidence = observed.values
                .distinctBy { it.requestedTimeMs }
                .sortedBy { abs(it.requestedTimeMs - boundaryMs) }
                .take(12)
                .sortedBy { it.requestedTimeMs }

            return TransitionMark(
                eventBoundaryMs = actualBoundaryPtsMs,
                actualFramePtsMs = actualBoundaryPtsMs,
                fromNumber = bracket.fromNumber,
                toNumber = bracket.toNumber,
                confidence = confidence,
                evidence = compactEvidence
            )
        } finally {
            prefetchedFrames.values.forEach(FrameSample::close)
            prefetchedFrames.clear()
        }
    }

    private fun generateFallbackTimes(startMs: Long, endMs: Long, durationMs: Long): List<Long> {
        val result = ArrayList<Long>()
        var time = startMs.coerceIn(0L, durationMs)
        val end = endMs.coerceIn(time, durationMs)
        while (time < end) {
            result += time
            time += 250L
        }
        result += end
        return result.distinct()
    }

    private fun crop(source: Bitmap, window: ScanWindow): Bitmap {
        val normalized = window.normalized()
        val left = floor(source.width * normalized.xFraction).toInt().coerceIn(0, source.width - 1)
        val top = floor(source.height * normalized.yFraction).toInt().coerceIn(0, source.height - 1)
        val right = ceil(source.width * (normalized.xFraction + normalized.widthFraction)).toInt()
            .coerceIn(left + 1, source.width)
        val bottom = ceil(source.height * (normalized.yFraction + normalized.heightFraction)).toInt()
            .coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    private fun prepareForOcr(source: Bitmap): Bitmap {
        val minSide = min(source.width, source.height)
        val maxSide = max(source.width, source.height)
        val scale = when {
            minSide < MIN_OCR_SIDE -> MIN_OCR_SIDE.toFloat() / minSide.coerceAtLeast(1)
            maxSide > MAX_OCR_SIDE -> MAX_OCR_SIDE.toFloat() / maxSide
            else -> 1f
        }
        if (scale == 1f) return source
        return Bitmap.createScaledBitmap(
            source,
            max(32, (source.width * scale).toInt()),
            max(32, (source.height * scale).toInt()),
            true
        )
    }

    private companion object {
        const val SCANNER_VERSION = "v1-sparse-pts-ocr"
        const val MIN_OCR_SIDE = 192
        const val MAX_OCR_SIDE = 512
        const val FIRST_STATE_CONFIRMATION_WINDOW_MS = 1_000L
    }
}

internal fun coarseCacheHits(
    parsedNumber: Int?,
    aggressive: Boolean,
    aggressiveSatisfied: Boolean
): Boolean = parsedNumber != null || !aggressive || aggressiveSatisfied
