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

    private enum class OcrStage { Coarse, Binary, Confirmation, Retry }

    private data class RecognitionLane(
        val sampler: FrameSampler,
        val recognizer: DigitRecognizer,
        val targetFrameWidthPx: Int,
        val coarseCache: HashMap<Long, DigitEvidence> = HashMap(),
        val exactCache: HashMap<Long, DigitEvidence> = HashMap(),
        val aggressiveSatisfied: MutableSet<Long> = HashSet(),
        val pixels: RoiRecognitionCache = RoiRecognitionCache(),
        val independentReads: Boolean = false
    ) {
        var adaptiveOverlays = CoarseOverlayCache(.75f)
        val shadow = NumericTemplateShadow()
        val thresholdMemo = ThresholdMemo()
        var lastCoarseThumb: IntArray? = null
        var lastCoarseEvidence: DigitEvidence? = null
        var lastCoarseWidth: Int = 0
        var lastCoarseHeight: Int = 0
        var coarsePixelBuffer: IntArray = IntArray(0)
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
        val latencies = ScanLatency()
        fun count(key: String, value: Long = 1L) {
            telemetry.computeIfAbsent(key) { java.util.concurrent.atomic.AtomicLong() }.addAndGet(value)
            latencies.record(key, value)
        }
        fun now()=android.os.SystemClock.elapsedRealtime()
        count("requestedParallelLanes",request.maxParallelRefinements.toLong())
        count("coarseWidthPx",request.targetFrameWidthPx.toLong())
        count("fallbackWidthPx",request.fallbackFrameWidthPx.toLong())
        val turbo45 = request.profile in setOf(ScanProfile.FAST_TURBO_45,ScanProfile.HYPER_15,ScanProfile.HYPER_10)
        val reusePixels = request.profile == ScanProfile.FAST_REUSE || turbo45
        val singleLaneFast = isSingleLaneIndexedFast(request.profile, request.indexedRefinement, request.maxParallelRefinements)
        val roi = request.roi.normalized()

        fun pixelCache() = RoiRecognitionCache(if (request.profile == ScanProfile.FAST_REUSE) 16 else 4)

        fun configureSampler(sampler: FrameSampler) {
            if (request.indexedRefinement) sampler.enableIndexedRefinement()
            sampler.bindDecodeRoi(roi)
            if (request.profile == ScanProfile.FAST_REUSE && request.maxParallelRefinements > 1) {
                (sampler as? MediaRetrieverFrameSampler)?.enableLongScanReuse(request.targetFrameWidthPx)
            }
        }

        fun ScanLaneResources.openLane(width: Int): RecognitionLane {
            val sampler = own(samplerFactory(request.sourceUri))
            configureSampler(sampler)
            return RecognitionLane(sampler, own(recognizerFactory()), width, pixels = pixelCache())
        }

        fun ScanLaneResources.withBaseLane(base: RecognitionLane, size: Int) =
            List(size) { if (it == 0) base else openLane(base.targetFrameWidthPx) }

        suspend fun emitCore(event: CoreActivityEvent) {
            try {
                onCoreActivity(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Diagnostic telemetry must never change scan decisions or timestamps.
            }
        }

        samplerFactory(request.sourceUri).use { sampler ->
            recognizerFactory().use { recognizer ->
                val metadata = sampler.metadata
                require(metadata.durationMs > 0L) { "Video duration is unavailable" }
                require(metadata.encodedWidth > 0 && metadata.encodedHeight > 0) { "Video dimensions are unavailable" }
                require(metadata.rotationDegrees in setOf(0, 90, 180, 270)) { "Unsupported rotation" }
                configureSampler(sampler)

                val primaryLane = RecognitionLane(
                    sampler = sampler,
                    recognizer = recognizer,
                    targetFrameWidthPx = request.targetFrameWidthPx,
                    pixels = pixelCache()
                )

                suspend fun fetchFrame(
                    lane: RecognitionLane,
                    safeTime: Long,
                    exactPresentationTime: Boolean,
                    prefetchedFrame: FrameSample? = null
                ): FrameSample? {
                    if (prefetchedFrame != null) return prefetchedFrame
                    val decodeStarted = now()
                    count(if (exactPresentationTime) "exactFrameRequests" else "coarseFrameRequests")
                    return try {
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

                suspend fun fetchCoarseRoi(lane: RecognitionLane, timeMs: Long): FrameSample? {
                    val frame = fetchFrame(lane, timeMs, exactPresentationTime = false) ?: return null
                    if (frame.roiAlreadyApplied) return frame
                    val cropStarted = now()
                    val cropped = try {
                        crop(frame.bitmap, roi)
                    } catch (failure: Throwable) {
                        frame.close()
                        throw failure
                    } finally {
                        count("cropWorkMs", now() - cropStarted)
                    }
                    // Android may return the source itself for a full-frame ROI. In that
                    // case keep the original ownership and wait for OCR before reading on.
                    if (cropped === frame.bitmap) return frame
                    frame.close()
                    return frame.copy(bitmap = cropped, roiAlreadyApplied = true)
                }

                suspend fun recognizeWithLane(
                    lane: RecognitionLane,
                    timeMs: Long,
                    exactPresentationTime: Boolean,
                    aggressive: Boolean,
                    prefetchedFrame: FrameSample? = null,
                    lookahead: CoarseLookahead<FrameSample>? = null,
                    nextCheckpointMs: Long? = null,
                    stage: OcrStage = OcrStage.Coarse
                ): DigitEvidence {
                    currentCoroutineContext().ensureActive()
                    val currentStage = if (lane.independentReads) OcrStage.Retry else stage
                    count("ocr${currentStage}Probes")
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
                        if (prefetchedFrame != null) {
                            count("refinementForwardFillsUnused")
                            prefetchedFrame.close()
                        }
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
                    if (prefetchedFrame != null) count("refinementForwardFillsConsumed")
                    val fetchedFrame = if (lookahead != null) {
                        lookahead.read(safeTime)
                    } else {
                        fetchFrame(lane, safeTime, exactPresentationTime, prefetchedFrame)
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
                    try {
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.FRAME_FETCH,
                                "decoded",
                                "frame=${frame.bitmap.width}x${frame.bitmap.height}",
                                requestedTimeMs = safeTime,
                                actualFramePtsMs = frame.presentationTimeMs
                            )
                        )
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
                        val needsCrop = !frame.roiAlreadyApplied && lookahead == null
                        val cropped = if (needsCrop) crop(frame.bitmap, roi) else frame.bitmap
                        if (needsCrop) count("cropWorkMs", now() - cropStarted)
                        try {
                            // Keep FAST's confirmation, retry and coarse policies independent
                            // of the more permissive FAST_REUSE profile. Only compare detached
                            // exact codec crops within this primary decoder/OCR lane.
                            val fastExact = singleLaneFast && lane === primaryLane && exactPresentationTime &&
                                frame.roiAlreadyApplied && frame.provider == "mediaCodec" &&
                                frame.presentationTimeMs == safeTime
                            val adaptive = request.profile == ScanProfile.FAST_REUSE && !lane.independentReads
                            // A retry must not repeat a cached answer from the failed attempt.
                            val reuseRead = reusePixels && !lane.independentReads && (!adaptive || currentStage != OcrStage.Retry)
                            if (adaptive && lane.pixels.bindReader(frame.provider, exactPresentationTime)) {
                                lane.adaptiveOverlays = CoarseOverlayCache(.75f)
                                lane.lastCoarseThumb = null
                                lane.lastCoarseEvidence = null
                                lane.shadow.reset()
                                lane.thresholdMemo.reset()
                            }
                            val overlays = if (adaptive) lane.adaptiveOverlays else coarseOverlays
                            if (fastExact) {
                                count("fastExactRoiChecks")
                                val hit = lane.pixels.match(cropped, aggressive)
                                if (hit != null) {
                                    count("fastExactRoiHits")
                                    reusedCrops.incrementAndGet()
                                    return hit.atExactFrame(safeTime, frame.presentationTimeMs)
                                        .also { cache[safeTime] = it }
                                }
                            }
                            var shape: CoarseOverlayCache.Shape? = null
                            if (reuseRead) {
                                val samePixels = lane.pixels.match(cropped, aggressive)
                                    ?.takeIf { !adaptive || it.mayReuseRoi(exactPresentationTime, frame.presentationTimeMs, safeTime) }
                                if (samePixels == null && !exactPresentationTime) {
                                    shape = lane.pixels.currentShape(overlays)
                                }
                                val previous = samePixels ?: overlays.match(shape)?.takeIf {
                                    !adaptive || it.mayReuseRoi(false, null, safeTime)
                                }

                                if (previous != null) {
                                    count(when {
                                        samePixels == null -> "coarseShapeHits"
                                        exactPresentationTime -> "exactPixelHits"
                                        else -> "coarsePixelHits"
                                    })
                                    reusedCrops.incrementAndGet()
                                    return previous.copy(
                                        requestedTimeMs = safeTime,
                                        actualFramePtsMs = frame.presentationTimeMs.takeIf { exactPresentationTime },
                                        branch = if (samePixels != null) "identical-roi" else "confirmed-coarse-overlay",
                                        elapsedMs = 0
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
                                if (!exactPresentationTime && !lane.independentReads && (!adaptive || reuseRead)) {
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
                                    if (previousCanGate &&
                                        preOcrShouldSkip(previousThumb, currentCoarseThumb, false) &&
                                        (!adaptive || (previousEvidence?.mayReuseRoi(false, null, safeTime) == true &&
                                            stableCoarseThumb(previousThumb, currentCoarseThumb, previousEvidence.parsedNumber == null)))
                                    ) {
                                        count("preOcrGateSkips")
                                        if (aggressive) lane.aggressiveSatisfied += safeTime
                                        return previousEvidence!!.copy(
                                            requestedTimeMs = safeTime,
                                            actualFramePtsMs = frame.presentationTimeMs,
                                            elapsedMs = 0L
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
                                // The full frame has already been released. Overlap just the
                                // next assigned checkpoint with OCR, never two sampler calls.
                                if (lookahead != null && frame.roiAlreadyApplied && nextCheckpointMs != null &&
                                    nextCheckpointMs !in lane.coarseCache
                                ) {
                                    lookahead.start(nextCheckpointMs)
                                    count("coarseReadsStartedAhead")
                                }
                                val thresholdRequest = if (adaptive && aggressive &&
                                    (currentStage == OcrStage.Coarse || currentStage == OcrStage.Binary) &&
                                    (!exactPresentationTime || frame.presentationTimeMs == safeTime)
                                ) ThresholdMemo.Request(lane.thresholdMemo, safeTime, frame.provider, exactPresentationTime)
                                else null
                                count("ocr${currentStage}Requests")
                                val recognition = trackOcrRequest(
                                    readInferenceCount = { lane.recognizer.inferenceCount },
                                    addInferenceCount = {
                                        ocrInferences.addAndGet(it)
                                        count("ocr${currentStage}Inferences", it.toLong())
                                    },
                                    nowMs = ::now,
                                    count = ::count
                                ) {
                                    try {
                                        val backend = lane.recognizer
                                        if (backend is MlKitDigitRecognizer) {
                                            backend.recognizeMeasured(prepared, aggressive, ::count, thresholdRequest)
                                        } else backend.recognize(prepared, aggressive)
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
                                    topologyDecision = recognition.topologyDecision?.name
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
                                    if (fastExact && it.canMemoizeFastExact()) lane.pixels.remember(it)
                                    if (reuseRead) {
                                        if (adaptive && recognition.branch != "verified-threshold") {
                                            lane.pixels.recordShadow(lane.shadow, it, ::count)
                                        }
                                        if (!adaptive || it.mayReuseRoi(exactPresentationTime, frame.presentationTimeMs, safeTime)) {
                                            lane.pixels.remember(it)
                                        }
                                        // A memo hit cannot independently promote another classifier.
                                        if (it.branch != "verified-threshold") overlays.observe(shape, it)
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
                    val laneCount = if (lane.independentReads) 1 else laneCountForCheckpoints(times.size, request.maxParallelRefinements)
                    val overlap = !lane.independentReads && times.size >= 3 && request.useKeyframeCoarseSeeking &&
                        allowCoarseLookahead(request.profile, request.indexedRefinement, request.maxParallelRefinements)
                    val completed = AtomicInteger(0)
                    return ScanLaneResources().use { resources ->
                        val lanes = resources.withBaseLane(lane, laneCount)
                        val ordered = coroutineScope {
                            lanes.mapIndexed { laneIndex, workerLane ->
                                async(Dispatchers.Default) {
                                    val lookahead = if (overlap && workerLane.sampler is MediaRetrieverFrameSampler) {
                                        CoarseLookahead(this) { time -> fetchCoarseRoi(workerLane, time) }
                                    } else null
                                    try {
                                        (laneIndex until times.size step laneCount).map { index ->
                                            currentCoroutineContext().ensureActive()
                                            val time = times[index]
                                            val evidence = recognizeWithLane(
                                                workerLane,
                                                time,
                                                exactPresentationTime = false,
                                                aggressive = true,
                                                lookahead = lookahead,
                                                nextCheckpointMs = times.getOrNull(index + laneCount),
                                                stage = if (lane === primaryLane) OcrStage.Coarse else OcrStage.Retry
                                            )
                                            val done = completed.incrementAndGet()
                                            onProgress(
                                                DetectionProgress(
                                                    "coarse_scan",
                                                    "$label $done/${times.size} at ${formatTimestampMs(time)}: ${evidence.parsedNumber ?: "none"}",
                                                    (progressStart + done * progressSpan / times.size).coerceIn(0, 98)
                                                )
                                            )
                                            index to StatePoint(time, evidence.parsedNumber, evidence)
                                        }
                                    } finally {
                                        lookahead?.discard()
                                    }
                                }
                            }.awaitAll().flatten().sortedBy { it.first }.map { it.second }
                        }
                        lanes.filter { it !== lane }.forEach { extra -> lane.coarseCache.putAll(extra.coarseCache) }
                        ordered
                    }.also {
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
                            recognize = { timeMs, exact, aggressive, prefetched, stage ->
                                recognizeWithLane(lane, timeMs, exact, aggressive, prefetched,
                                    stage = if (baseLane === primaryLane) stage else OcrStage.Retry)
                            },
                            emitCore = ::emitCore,
                            countMetric = ::count,
                            countDecodedFrame = { decodedFrames.incrementAndGet(); Unit },
                            groupedConfirmation = reusePixels,
                            deferDenseFill = canDeferDenseFill(
                                request.profile, request.indexedRefinement, request.maxParallelRefinements
                            ),
                            targetFrameWidthPx = lane.targetFrameWidthPx,
                            candidateIndex = index + 1,
                            candidateCount = brackets.size
                        )
                    }

                    if (brackets.isEmpty()) return confirmed to failed
                    val laneCount = if (baseLane.independentReads) 1 else laneCountForBrackets(brackets.size, request.maxParallelRefinements)
                    val outcomes = ScanLaneResources().use { resources ->
                        val lanes = resources.withBaseLane(baseLane, laneCount)
                        if (laneCount > 1) {
                            emitCore(
                                CoreActivityEvent(
                                    CoreActivityStage.PTS_CONFIRMATION,
                                    "parallel-refinement",
                                    "$laneCount independent decoder/OCR lanes"
                                )
                            )
                        }
                        coroutineScope {
                            lanes.mapIndexed { laneIndex, lane ->
                                async(Dispatchers.Default) {
                                    brackets.withIndex()
                                        .filter { it.index % laneCount == laneIndex }
                                        .map { indexed -> indexed.index to refineOne(indexed.index, indexed.value, lane) }
                                }
                            }.awaitAll().flatten().sortedBy { it.first }
                        }
                    }.also {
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

                suspend fun probeUnreadableCounter(coarse: List<StatePoint>): RecognitionLane? {
                    val times = unreadableProbeTimes(
                        request.profile, request.targetFrameWidthPx, request.fallbackFrameWidthPx, coarse
                    )
                    if (times.isEmpty()) return null
                    // The original lane is idle. Keep the warmed decoder and recognizer but start
                    // independent caches at the new size. Never propagate a blank via the luma gate.
                    val retry = RecognitionLane(sampler, recognizer, request.fallbackFrameWidthPx, independentReads = true)
                    val probeStarted = now()
                    val probes = times.mapIndexed { index, time ->
                        currentCoroutineContext().ensureActive()
                        onProgress(DetectionProgress(
                            "coarse_scan", "Checking unreadable counter at higher resolution (${index + 1}/${times.size})",
                            66 + index * 14 / times.size
                        ))
                        count("unreadableCounterProbes")
                        recognizeWithLane(retry, time, exactPresentationTime = false, aggressive = true)
                    }
                    count("unreadableCounterProbeWallMs", now() - probeStarted)
                    count("unreadableCounterParsed", probes.count { it.parsedNumber != null }.toLong())
                    return retry.takeIf { supportsCounterRetry(probes) }
                }

                suspend fun standardFastFallback(
                    reason: String,
                    recoveryLane: RecognitionLane? = null
                ): Triple<List<StatePoint>, List<TransitionBracket>, List<TransitionMark>> {
                    val fallbackStarted=now()
                    count("fullFallbackPasses")
                    warnings += when {
                        recoveryLane != null -> "Counter recovery used ${request.fallbackFrameWidthPx}px checkpoints after unreadable 30-second scan"
                        turbo45 -> "Turbo 45s fell back to the proven 30-second scan: $reason"
                        else -> "Monotonic turbo fell back to the proven 30-second scan: $reason"
                    }
                    emitCore(
                        CoreActivityEvent(
                            CoreActivityStage.MONOTONIC_PLANNING,
                            "fallback",
                            reason
                        )
                    )
                    onProgress(DetectionProgress("coarse_scan", "30-second safety fallback: $reason", 81))
                    return ScanLaneResources().use { resources ->
                        val fallbackLane = recoveryLane ?: resources.openLane(request.fallbackFrameWidthPx)
                        emitCore(
                            CoreActivityEvent(
                                CoreActivityStage.MONOTONIC_PLANNING,
                                "fallback-full-resolution",
                                "${request.fallbackFrameWidthPx}px decoder/OCR lane"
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
                    }.also {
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
                    // Neither exact probes nor retries can reverse these coarse fallback
                    // conditions. The full-resolution fallback starts with a fresh lane.
                    val tooFewReadable = turbo45 && hasTooFewReadableCheckpoints(coarse)
                    val skippedPreFallbackRefinement = shouldSkipTurboPreFallbackRefinement(
                        request.profile, nonSequential, tooFewReadable, hasBrackets = brackets.isNotEmpty()
                    )
                    val (standardMarks, failedStandard) = if (skippedPreFallbackRefinement) {
                        currentCoroutineContext().ensureActive()
                        count("turboPreFallbackRefinementShortCircuits")
                        count("turboPreFallbackBracketsSkipped", brackets.size.toLong())
                        emptyList<TransitionMark>() to emptyList<TransitionBracket>()
                    } else {
                        refineAll(brackets, progressStart = 65, progressSpan = 33)
                    }
                    val (retryMarks, unresolved) = if (request.retryFailedBracketsWithExact && failedStandard.isNotEmpty()) {
                        ScanLaneResources().use { resources ->
                            val retryLane = resources.openLane(request.fallbackFrameWidthPx)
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
                        detected.isEmpty() && !skippedPreFallbackRefinement -> "no confirmed transitions"
                        tooFewReadable -> "too few readable checkpoints"
                        else -> null
                    }
                    val recoveryLane = probeUnreadableCounter(coarse)
                    if (recoveryLane != null) {
                        count("unreadableCounterRetries")
                        val fallback = standardFastFallback("counter unreadable at initial resolution", recoveryLane)
                        val confirmed = confirmedCounterRecovery(fallback.second, fallback.third)
                        count("unreadableCounterRecovered", if (confirmed) 1L else 0L)
                        // Preserve the original scan-area guidance on ambiguous or partial retries.
                        finalTimeline = if (confirmed) fallback.first else timeline
                        finalBrackets = if (confirmed) fallback.second else brackets
                        marks = if (confirmed) fallback.third else detected
                    } else if (turbo45 && suspicious != null) {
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

                if (singleLaneFast || request.profile == ScanProfile.FAST_REUSE) {
                    count("nonSequentialSixNineBrackets", finalBrackets.count {
                        isSixNineJump(it.fromNumber, it.toNumber)
                    }.toLong())
                    count("nonSequentialSixNineMarks", marks.count {
                        isSixNineJump(it.fromNumber, it.toNumber)
                    }.toLong())
                    count("ambiguousSixNineMarks", marks.count { it.hasAmbiguousSixNineEvidence() }.toLong())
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
                    diagnosticMetrics = telemetry.mapValues { it.value.get() } + latencies.snapshot()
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
        recognize: suspend (Long, Boolean, Boolean, FrameSample?, OcrStage) -> DigitEvidence,
        targetFrameWidthPx: Int,
        emitCore: suspend (CoreActivityEvent) -> Unit,
        countMetric: (String, Long) -> Unit,
        countDecodedFrame: () -> Unit,
        groupedConfirmation: Boolean,
        deferDenseFill: Boolean,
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
        val enumerationStarted = android.os.SystemClock.elapsedRealtime()
        val enumerated = try {
            sampler.presentationTimesBetween(bracket.startMs, enumerationEndMs)
        } finally {
            countMetric("ptsEnumerationWorkMs", android.os.SystemClock.elapsedRealtime() - enumerationStarted)
        }
        var sampleTimes = enumerated
            .also {
                (sampler as? MediaRetrieverFrameSampler)?.restrictFilteredRefinement(bracket)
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
        var fill = ForwardFillCursor(emptyList())
        suspend fun fillThrough(through: Int) {
            fill.through(through) { index ->
                val time = sampleTimes[index]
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
                if (frame == null) {
                    countMetric("refinementForwardFillMisses", 1L)
                } else {
                    prefetchedFrames[time] = frame
                    countMetric("refinementForwardFills", 1L)
                    countMetric(if (frame.provider == "mediaCodec") "mediaCodecFrames" else "retrieverFrames", 1L)
                    if (frame.codecAttempted) countMetric("mediaCodecAttempts", 1L)
                    if (frame.codecAttempted && frame.provider != "mediaCodec") countMetric("mediaCodecFallbackFrames", 1L)
                    countDecodedFrame()
                }
            }
        }
        val boundaryProbes = BoundaryProbeMemo<Long>(bracket.toNumber)
        var confirming = false
        suspend fun valueAt(index: Int): BoundaryRead? {
            val time = sampleTimes[index]
            return boundaryProbes.probe(time) { attempt ->
                currentCoroutineContext().ensureActive()
                fillThrough(index)
                // A retry or miss needs a fresh request after the entire original
                // fill, so it sees exactly the old provider and decoder order.
                if ((attempt > 0 || time !in prefetchedFrames) && fill.remaining > 0) {
                    countMetric("refinementDeferredDrains", 1L)
                    fillThrough(Int.MAX_VALUE)
                }
                emitCore(
                    CoreActivityEvent(
                        CoreActivityStage.PTS_CONFIRMATION,
                        "sample",
                        "candidate=$candidateIndex/$candidateCount index=$index/${sampleTimes.lastIndex} attempt=$attempt",
                        requestedTimeMs = time,
                        actualFramePtsMs = time
                    )
                )
                // Keep ownership in the map until the recognizer has accepted the frame.
                // Cancellation during a progress callback still reaches the bracket cleanup.
                val supplied = if (attempt == 0) prefetchedFrames[time] else null
                val stage = when {
                    attempt > 0 -> OcrStage.Retry
                    confirming -> OcrStage.Confirmation
                    else -> OcrStage.Binary
                }
                val evidence = recognize(time, true, true, supplied, stage)
                if (supplied != null) prefetchedFrames.remove(time)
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
                    if (prefetchForwardFill(sampleTimes, fillRange)) {
                        fill = ForwardFillCursor(fillRange.filter { sampleTimes[it] !in observed })
                        if (deferDenseFill && sampler is MediaRetrieverFrameSampler && enumerated.isNotEmpty() &&
                            isDenseFillWindow(sampleTimes, fillRange)
                        ) {
                            countMetric("refinementDeferredWindows", 1L)
                        } else {
                            fillThrough(Int.MAX_VALUE)
                        }
                    }
                },
                beforeConfirmationProbe = { index, range ->
                    confirming = true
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
            fill.lastPending?.let { last ->
                (sampler as? MediaRetrieverFrameSampler)?.finishDeferredFill(sampleTimes[last])
                countMetric("refinementForwardFillsAvoided", fill.remaining.toLong())
            }
            countMetric("refinementForwardFillsUnused", prefetchedFrames.size.toLong())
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
