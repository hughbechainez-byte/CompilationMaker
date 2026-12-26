package com.hughbechainez.numberchangedetector.scanner

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Experimental persistent byte-buffer decoder. Only near-exact timestamp matches are accepted. */
internal class PersistentCodecSampler(context: Context, uri: Uri) : AutoCloseable {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec

    private var primed = false
    private var dirty = false
    private var inputEos = false
    private var lastEmittedPtsUs = Long.MIN_VALUE
    private var decodeRoi: ScanWindow? = null
    private var rotationDegrees = 0
    private val diagnosticMetrics = linkedMapOf<String, Long>()

    init {
        var created: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            created = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            created.configure(format, null, null, 0)
            created.start()
            codec = created
            increment("codecDecoderStarts")
        } catch (failure: Exception) {
            runCatching { created?.release() }
            extractor.release()
            throw failure
        }
    }

    fun bindDecodeRoi(window: ScanWindow, rotationDegrees: Int) {
        decodeRoi = window.normalized()
        this.rotationDegrees = rotationDegrees
    }

    internal fun drainDiagnosticMetrics(): Map<String, Long> = diagnosticMetrics.toMap().also { diagnosticMetrics.clear() }

    suspend fun frame(
        ms: Long, targetWidthPx: Int, rotationDegrees: Int, syncOnly: Boolean = false, filtered: Boolean = false
    ): FrameSample? {
        val targetUs = ms * 1_000L
        val canForward = !syncOnly && CodecFramePlanner.shouldForwardReuse(
            primed = primed,
            dirty = dirty,
            inputEos = inputEos,
            targetUs = targetUs,
            lastEmittedPtsUs = lastEmittedPtsUs
        )
        if (!canForward) {
            codec.flush()
            extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            inputEos = false
            primed = true
            dirty = false
            lastEmittedPtsUs = Long.MIN_VALUE
            increment("codecSeekFlushes")
            if (syncOnly && (extractor.sampleTime != targetUs ||
                extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0)
            ) {
                dirty = true
                increment("codecUnalignedCheckpoints")
                return null
            }
        } else {
            increment("codecForwardReuses")
        }

        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + FRAME_DEADLINE_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            currentCoroutineContext().ensureActive()
            if (!inputEos) {
                val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = requireNotNull(codec.getInputBuffer(inputIndex))
                    inputBuffer.clear()
                    val size = extractor.readSampleData(inputBuffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputEos = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            val outputIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            if (outputIndex >= 0) {
                lastEmittedPtsUs = info.presentationTimeUs
                try {
                    if (info.size > 0 &&
                        CodecFramePlanner.ptsMatches(info.presentationTimeUs, targetUs, requireExact = filtered)
                    ) {
                        val image = codec.getOutputImage(outputIndex)
                        if (image == null) {
                            increment("codecPtsMisses")
                            return null
                        }
                        image.use { decodedImage ->
                            val imageCrop = decodedImage.cropRect
                            val crop = CodecCrop(imageCrop.left, imageCrop.top, imageCrop.right, imageCrop.bottom)
                            val plan = CodecFramePlanner.plan(
                                crop = crop,
                                targetWidthPx = targetWidthPx,
                                rotationDegrees = rotationDegrees,
                                roi = decodeRoi
                            ) ?: run {
                                increment("codecPtsMisses")
                                return null
                            }
                            val planes = decodedImage.planes
                            if (planes.size < 3) {
                                increment("codecPtsMisses")
                                return null
                            }
                            val layouts = planes.map { plane ->
                                CodecPlaneLayout(
                                    position = plane.buffer.position(),
                                    rowStride = plane.rowStride,
                                    pixelStride = plane.pixelStride
                                )
                            }
                            val buffers = planes.map { it.buffer.duplicate() }
                            val inputPlan = if (filtered) plan.nativeRoiForFiltering() ?: return null else plan
                            val pixels = CodecFramePlanner.convertToArgb(inputPlan, layouts) { planeIndex, offset ->
                                buffers[planeIndex].get(offset).toInt() and 0xff
                            } ?: run {
                                increment("codecPtsMisses")
                                return null
                            }
                            increment("codecRoiPixels", pixels.size.toLong())
                            val raw = Bitmap.createBitmap(
                                pixels,
                                inputPlan.outputWidth,
                                inputPlan.outputHeight,
                                Bitmap.Config.ARGB_8888
                            )
                            val bitmap = if (!filtered) raw else try {
                                Bitmap.createScaledBitmap(raw, plan.outputWidth, plan.outputHeight, true)
                            } finally {
                                raw.recycle()
                            }
                            return FrameSample(
                                requestedTimeMs = ms,
                                presentationTimeMs = info.presentationTimeUs / 1_000L,
                                bitmap = bitmap,
                                provider = "mediaCodec",
                                codecAttempted = true,
                                roiAlreadyApplied = decodeRoi != null
                            )
                        }
                    }
                    if (info.size > 0 && info.presentationTimeUs < targetUs) increment("codecPrefixFrames")
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        inputEos = true
                        return null
                    }
                    if (info.presentationTimeUs > targetUs + CodecFramePlanner.PTS_TOLERANCE_US) {
                        increment("codecPtsMisses")
                        return null
                    }
                } finally {
                    codec.releaseOutputBuffer(outputIndex, false)
                }
            }
        }

        dirty = true
        increment("codecFrameTimeouts")
        return null
    }

    private fun increment(key: String, amount: Long = 1L) {
        diagnosticMetrics[key] = (diagnosticMetrics[key] ?: 0L) + amount
    }

    override fun close() {
        try {
            codec.release()
        } finally {
            extractor.release()
        }
    }

    private companion object {
        const val FRAME_DEADLINE_MS = 2_500L
        const val CODEC_TIMEOUT_US = 1_000L
    }
}
