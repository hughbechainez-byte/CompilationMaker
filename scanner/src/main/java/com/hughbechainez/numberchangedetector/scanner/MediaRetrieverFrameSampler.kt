package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

// withContext can discard a successful decoder return when cancellation wins the
// dispatch back to the caller. Keep ownership on this side until delivery succeeds.
internal suspend fun <T : AutoCloseable> readFrameOnIo(read: suspend () -> T?): T? {
    var pending: T? = null
    try {
        withContext(Dispatchers.IO) { pending = read() }
        return pending
    } catch (failure: Throwable) {
        pending?.close()
        throw failure
    }
}

class MediaRetrieverFrameSampler(
    context: Context,
    private val sourceUri: Uri
) : FrameSampler {
    private val enumeratedPresentationTimesMs = HashSet<Long>()
    private val appContext = context.applicationContext
    private val opened = openScanSource(
        allowDescriptor = sourceUri.scheme == "content",
        create = { MediaMetadataRetriever() },
        release = { it.release() }
    ) { reader, descriptor ->
        if (descriptor) {
            val asset = appContext.contentResolver.openAssetFileDescriptor(sourceUri, "r")
                ?: throw java.io.FileNotFoundException()
            asset.use {
                if (it.declaredLength >= 0L) {
                    reader.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
                } else {
                    check(it.startOffset == 0L)
                    reader.setDataSource(it.fileDescriptor)
                }
            }
        } else {
            reader.setDataSource(appContext, sourceUri)
        }
        readMetadata(reader)
    }
    private val retriever = opened.first
    override val metadata = opened.second

    private fun readMetadata(retriever: MediaMetadataRetriever) = SourceVideoMetadata(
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
    ): FrameSample? = readFrameOnIo {
        val safeTimeMs = timeMs.coerceIn(0L, metadata.durationMs)
        if (exactPresentationTime && safeTimeMs !in enumeratedPresentationTimesMs) {
            return@readFrameOnIo null
        }
        val portraitRotation = metadata.rotationDegrees == 90 || metadata.rotationDegrees == 270
        val sourceWidth = if (portraitRotation) metadata.encodedHeight else metadata.encodedWidth
        val sourceHeight = if (portraitRotation) metadata.encodedWidth else metadata.encodedHeight
        val width = targetWidthPx.coerceAtLeast(64)
        val height = max(1, (sourceHeight.toFloat() * width / sourceWidth).toInt())
        val syncOnly = longScanWidth == width && !exactPresentationTime && keyframeOnly &&
            safeTimeMs > 0L && checkpointMisses < MAX_FILTERED_MISSES
        val filtered = syncOnly || (exactPresentationTime && longScanWidth == width &&
            sparsePass && sparseMisses < MAX_FILTERED_MISSES)
        val tryCodec = indexed && !codecDisabled &&
            (filtered || (exactPresentationTime && useCodecForExactFrame(previousExactMs, safeTimeMs)))
        if (tryCodec) {
            var decoder = codecSampler
            try {
                if (decoder == null) {
                    decoder = PersistentCodecSampler(appContext, sourceUri).also { codecSampler = it }
                    decoder.bindDecodeRoi(decodeRoi ?: ScanWindow(0f, 0f, 1f, 1f), metadata.rotationDegrees)
                }
                val decoded = decoder.frame(safeTimeMs, width, metadata.rotationDegrees, syncOnly, filtered)
                addCodecDiagnostics(decoder.drainDiagnosticMetrics())
                if (decoded != null) {
                    consecutiveCodecHardFailures = 0
                    if (filtered) {
                        if (syncOnly) checkpointMisses = 0 else sparseMisses = 0
                        addCodecDiagnostic(if (syncOnly) "filteredCheckpoints" else "filteredExactFrames")
                    }
                    if (exactPresentationTime) previousExactMs = safeTimeMs
                    return@readFrameOnIo decoded
                }
                if (filtered) {
                    if (syncOnly) checkpointMisses++ else sparseMisses++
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
            return@readFrameOnIo null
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
    private var longScanWidth: Int? = null
    private var checkpointMisses = 0
    private var sparseMisses = 0
    private var sparsePass = false
    internal fun restrictFilteredRefinement(bracket: TransitionBracket) {
        sparsePass = sparsePass && bracket.supportsFilteredRefinement()
    }

    internal fun enableLongScanReuse(width: Int) {
        if (!indexed || metadata.durationMs < 30 * 60_000L || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        val crop = CodecCrop(0, 0, metadata.encodedWidth, metadata.encodedHeight)
        val plan = CodecFramePlanner.plan(crop, width, metadata.rotationDegrees, decodeRoi) ?: return
        if (plan.nativeRoiForFiltering() != null) longScanWidth = width
    }
    // Select the same provider as a full scheduled fill, even if its tail was
    // unnecessary. PersistentCodecSampler independently tracks real decoder PTS
    // and checks every returned frame. This hint never marks a frame as decoded.
    private var previousExactMs: Long? = null
    internal fun finishDeferredFill(lastScheduledMs: Long) {
        previousExactMs = lastScheduledMs
    }
    private var codecSampler: PersistentCodecSampler? = null
    private var codecDisabled = false
    private var consecutiveCodecHardFailures = 0
    private var decodeRoi: ScanWindow? = null
    private val codecDiagnosticMetrics = linkedMapOf<String, Long>().apply {
        if (opened.third) put("sourceDescriptorRecoveries", 1L)
    }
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

    override fun presentationTimesBetween(startMs: Long, endMs: Long): List<Long> {
        sparsePass = false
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
            var wholeMilliseconds = true
            while (inspected < MAX_REFINEMENT_SAMPLES) {
                val sampleUs = extractor.sampleTime
                if (sampleUs < 0L || sampleUs > endUs) break
                if (sampleUs >= startUs) {
                    if (sampleUs % 1_000L != 0L) wholeMilliseconds = false
                    result += sampleUs / 1_000L
                }
                inspected++
                if (!extractor.advance()) break
            }
            sparsePass = longScanWidth != null && sparseCodecBracket(result, wholeMilliseconds)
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
        const val MAX_FILTERED_MISSES = 3
    }
}
