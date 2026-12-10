package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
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
        val tryCodec=indexed && exactPresentationTime && !codecDisabled && metadata.rotationDegrees == 0
        if (tryCodec) {
            try {
                val decoder=codecSampler ?: PersistentCodecSampler(appContext,sourceUri).also { codecSampler=it }
                decoder.frame(safeTimeMs,width,height)?.let { return@withContext it }
            } catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
            catch(failure:Exception) { codecDisabled=true;runCatching { codecSampler?.close() };codecSampler=null }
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
        }.getOrNull() ?: return@withContext null

        FrameSample(
            requestedTimeMs = safeTimeMs,
            presentationTimeMs = safeTimeMs.takeIf { exactPresentationTime },
            bitmap = raw,
            codecAttempted = tryCodec
        )
    }

    private var indexed = false
    private var codecSampler: PersistentCodecSampler? = null
    private var codecDisabled = false
    private var persistentExtractor: MediaExtractor? = null
    override fun enableIndexedRefinement() { indexed = true }

    override fun presentationTimesBetween(startMs: Long, endMs: Long): List<Long> {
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
    }
}
