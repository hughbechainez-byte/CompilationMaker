package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import kotlinx.coroutines.ensureActive
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

class MediaRetrieverFrameSampler(
    context: Context,
    private val sourceUri: Uri
) : FrameSampler {
    private val enumeratedPresentationTimesMs = HashSet<Long>()
    private val appContext = context.applicationContext
    private val retriever = MediaMetadataRetriever().apply {
        setDataSource(appContext, sourceUri)
    }

    override val metadata: SourceVideoMetadata = SourceVideoMetadata(
        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
        encodedWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        encodedHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        rotationDegrees = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull()?.let { ((it % 360) + 360) % 360 } ?: 0,
        frameRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
        } else null
    )

    override suspend fun frameAt(
        timeMs: Long,
        targetWidthPx: Int,
        exactPresentationTime: Boolean,
        keyframeOnly: Boolean
    ): FrameSample? = withContext(Dispatchers.IO) {
        val safeTimeMs = timeMs.coerceIn(0L, metadata.durationMs)
        if (exactPresentationTime && safeTimeMs !in enumeratedPresentationTimesMs) {
            return@withContext null
        }
        val portraitRotation = metadata.rotationDegrees == 90 || metadata.rotationDegrees == 270
        val sourceWidth = if (portraitRotation) metadata.encodedHeight else metadata.encodedWidth
        val sourceHeight = if (portraitRotation) metadata.encodedWidth else metadata.encodedHeight
        val width = targetWidthPx.coerceAtLeast(64)
        val height = max(1, (sourceHeight.toFloat() * width / sourceWidth).toInt())
        val tryCodec = indexed && exactPresentationTime && !codecDisabled &&
            useCodecForExactFrame(previousExactMs, safeTimeMs)
        if (tryCodec) {
            var decoder = codecSampler
            try {
                if (decoder == null) {
                    decoder = PersistentCodecSampler(appContext, sourceUri).also { codecSampler = it }
                    decoder.bindDecodeRoi(decodeRoi ?: ScanWindow(0f, 0f, 1f, 1f), metadata.rotationDegrees)
                }
                val decoded = decoder.frame(safeTimeMs, width, metadata.rotationDegrees)
                addCodecDiagnostics(decoder.drainDiagnosticMetrics())
                if (decoded != null) {
                    consecutiveCodecHardFailures = 0
                    previousExactMs = safeTimeMs
                    return@withContext decoded
                }
            } catch (cancelled: CancellationException) {
                decoder?.let { addCodecDiagnostics(it.drainDiagnosticMetrics()) }
                throw cancelled
            } catch (_: Exception) {
                decoder?.let { addCodecDiagnostics(it.drainDiagnosticMetrics()) }
                addCodecDiagnostic("codecHardFailures")
                consecutiveCodecHardFailures++
                runCatching { decoder?.close() }
                codecSampler = null
                if (consecutiveCodecHardFailures >= MAX_CODEC_HARD_FAILURES) codecDisabled = true
            }
        }
        val raw = runCatching {
            val option = if (keyframeOnly) {
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            } else {
                MediaMetadataRetriever.OPTION_CLOSEST
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    safeTimeMs * 1_000L,
                    option,
                    width,
                    height
                ) ?: retriever.getFrameAtTime(safeTimeMs * 1_000L, option)
            } else {
                retriever.getFrameAtTime(safeTimeMs * 1_000L, option)
            }
        }.getOrNull() ?: run {
            if (exactPresentationTime) previousExactMs = safeTimeMs
            return@withContext null
        }

        if (exactPresentationTime) previousExactMs = safeTimeMs

        FrameSample(
            requestedTimeMs = safeTimeMs,
            presentationTimeMs = safeTimeMs.takeIf { exactPresentationTime },
            bitmap = raw,
            codecAttempted = tryCodec
        )
    }

    private var indexed = false
    private var previousExactMs: Long? = null
    private var codecSampler: PersistentCodecSampler? = null
    private var codecDisabled = false
    private var consecutiveCodecHardFailures = 0
    private var decodeRoi: ScanWindow? = null
    private val codecDiagnosticMetrics = linkedMapOf<String, Long>()
    private var persistentExtractor: MediaExtractor? = null
    override fun enableIndexedRefinement() { indexed = true }

    override fun bindDecodeRoi(window: ScanWindow) {
        decodeRoi = window.normalized()
        codecSampler?.bindDecodeRoi(decodeRoi!!, metadata.rotationDegrees)
    }

    internal fun consumeCodecDiagnosticMetrics(): Map<String, Long> =
        codecDiagnosticMetrics.toMap().also { codecDiagnosticMetrics.clear() }

    override fun currentPtsIndex(): PtsIndex? = null

    private fun addCodecDiagnostics(metrics: Map<String, Long>) {
        metrics.forEach { (key, value) -> addCodecDiagnostic(key, value) }
    }

    private fun addCodecDiagnostic(key: String, value: Long = 1L) {
        codecDiagnosticMetrics[key] = (codecDiagnosticMetrics[key] ?: 0L) + value
    }

    override suspend fun bracketEndpointEvidence(lastPtsMs: Long): BracketEndpointEvidence? {
        // Only use the already-open, selected track; do not open a new/content source
        // for an optional correction. Without seeing EOF, decode order proves nothing.
        if (metadata.durationMs !in 1L..MAX_ENDPOINT_PROOF_SOURCE_MS) return null
        val extractor = persistentExtractor ?: return null
        val context = kotlinx.coroutines.currentCoroutineContext()
        val started = android.os.SystemClock.elapsedRealtime()
        context.ensureActive()
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var first = Long.MAX_VALUE
        var second = Long.MAX_VALUE
        var endpointUs: Long? = null
        val bucketCounts = HashMap<Long, Int>()
        repeat(MAX_ENDPOINT_PROOF_SAMPLES) { index ->
            if (index % 32 == 0) {
                context.ensureActive()
                if (android.os.SystemClock.elapsedRealtime() - started >= ENDPOINT_PROOF_BUDGET_MS) return null
            }
            val sampleUs = extractor.sampleTime
            if (sampleUs < 0L) return null
            val ptsMs = sampleUs / 1_000L
            if (ptsMs >= lastPtsMs && ptsMs - lastPtsMs <= 250L) {
                bucketCounts[ptsMs] = ((bucketCounts[ptsMs] ?: 0) + 1).coerceAtMost(2)
            }
            if (ptsMs == lastPtsMs) {
                if (endpointUs != null && endpointUs != sampleUs) return null
                endpointUs = sampleUs
            }
            if (ptsMs > lastPtsMs) {
                if (sampleUs < first) {
                    second = first
                    first = sampleUs
                } else if (sampleUs > first && sampleUs < second) {
                    second = sampleUs
                }
            }
            if (!extractor.advance()) {
                val endpoint = endpointUs ?: return null
                if (android.os.SystemClock.elapsedRealtime() - started >= ENDPOINT_PROOF_BUDGET_MS ||
                    (first != Long.MAX_VALUE && first - endpoint < 1_000L) ||
                    (second != Long.MAX_VALUE && (second - endpoint >= 250_000L || second - first < 1_000L))) return null
                val following = listOf(first, second).filter { it != Long.MAX_VALUE }.map { it / 1_000L }
                // Include every decoded-order stamp, even after the first two minima
                // and including duplicate raw timestamps. Only unique ms buckets qualify.
                if (bucketCounts[lastPtsMs] != 1 || following.any { bucketCounts[it] != 1 }) return null
                return BracketEndpointEvidence(following, first == Long.MAX_VALUE)
            }
        }
        return null
    }

    internal fun newEndpointProofSampler(): FrameSampler {
        val owner = this
        val decoder = PersistentCodecSampler(appContext, sourceUri)
        try {
            decodeRoi?.let { decoder.bindDecodeRoi(it, metadata.rotationDegrees) }
            return object : FrameSampler by owner {
                override suspend fun frameAt(timeMs: Long, targetWidthPx: Int, exactPresentationTime: Boolean,
                    keyframeOnly: Boolean): FrameSample? =
                    decoder.frame(timeMs, targetWidthPx, owner.metadata.rotationDegrees)

                override fun close() = decoder.close()
            }
        } catch (failure: Throwable) {
            runCatching { decoder.close() }
            throw failure
        }
    }

    override fun presentationTimesBetween(startMs: Long, endMs: Long): List<Long> {
        if (scanBuildsPtsIndex() && indexed) {
            val index = currentPtsIndex()
            if (index?.complete == true && endMs <= (index.stamps.lastOrNull()?.ptsMs ?: Long.MIN_VALUE)) {
                return presentationTimesFromIndex(index, startMs, endMs).also {
                    enumeratedPresentationTimesMs.addAll(it)
                }
            }
        }
        val startUs = startMs.coerceAtLeast(0L) * 1_000L
        val endUs = endMs.coerceAtLeast(startMs) * 1_000L
        val existing = persistentExtractor
        val extractor = existing ?: MediaExtractor()
        return try {
            if (existing == null) {
            extractor.setDataSource(appContext, sourceUri, null)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return emptyList()
            extractor.selectTrack(track)
            if (indexed) persistentExtractor = extractor
            }
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val result = ArrayList<Long>()
            var inspected = 0
            while (inspected < MAX_REFINEMENT_SAMPLES) {
                val sampleUs = extractor.sampleTime
                if (sampleUs < 0L || sampleUs > endUs) break
                if (sampleUs >= startUs) result += sampleUs / 1_000L
                inspected++
                if (!extractor.advance()) break
            }
            result.distinct().also { enumeratedPresentationTimesMs.addAll(it) }
        } finally {
            if (persistentExtractor !== extractor) extractor.release()
        }
    }

    override fun close() {
        runCatching { codecSampler?.close() }
        codecSampler=null
        persistentExtractor?.release()
        persistentExtractor = null
        retriever.release()
    }

    private companion object {
        const val MAX_REFINEMENT_SAMPLES = 200_000
        const val MAX_CODEC_HARD_FAILURES = 3
        // Optional whole-track proof is deliberately limited to short sources.
        const val MAX_ENDPOINT_PROOF_SOURCE_MS = 90_000L
        const val MAX_ENDPOINT_PROOF_SAMPLES = 8_192
        const val ENDPOINT_PROOF_BUDGET_MS = 350L
    }
}
