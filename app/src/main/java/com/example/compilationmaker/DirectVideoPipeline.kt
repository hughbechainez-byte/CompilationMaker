package com.example.compilationmaker

import android.content.Context
import android.graphics.Bitmap
import android.media.metrics.LogSessionId
import android.view.Surface
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.OnInputFrameProcessedListener
import androidx.media3.common.SurfaceInfo
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.TimestampIterator
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.AssetLoader
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.Transformer
import java.util.concurrent.Executor

/**
 * Media3 1.9.3 normally draws decoded frames through GL. For unmodified SDR video, let the
 * decoder render into the encoder surface directly. Media3 still clips, encodes and muxes.
 * Each attempt owns one pipeline. Any unsupported format or timing mismatch rejects the attempt.
 */
@RequiresApi(31)
@OptIn(UnstableApi::class)
internal class DirectVideoPipeline(
    private val frames: DirectFrameLedger,
    private val fastExport: Boolean = false
) {
    private data class Source(val width: Int, val height: Int, val space: Int) {
        val color = ColorInfo.Builder().setColorSpace(space).setColorRange(C.COLOR_RANGE_LIMITED)
            .setColorTransfer(C.COLOR_TRANSFER_SDR).build()
    }

    @Volatile var decoderName: String? = null
        private set
    @Volatile private var source: Source? = null
    @Volatile private var processor: Processor? = null
    @Volatile private var checkedEncoder = false

    fun configure(builder: Transformer.Builder, context: Context) {
        val decoders = Decoders(DefaultDecoderFactory.Builder(context).build())
        val loaders = DefaultAssetLoaderFactory(context, decoders, Clock.DEFAULT, null)
        builder.setAssetLoaderFactory { item, looper, listener, settings ->
            val tracks = object : AssetLoader.Listener by listener {
                override fun onTrackAdded(inputFormat: Format, supportedOutputTypes: Int): Boolean {
                    // Read the original signal before Media3 substitutes a default working space.
                    if (MimeTypes.isVideo(inputFormat.sampleMimeType)) checkSource(inputFormat)
                    return listener.onTrackAdded(inputFormat, supportedOutputTypes)
                }
            }
            loaders.createAssetLoader(item, looper, tracks, settings)
        }
        builder.setEncoderFactory(Encoders(DefaultEncoderFactory.Builder(context).build()))
        builder.setVideoFrameProcessorFactory { _, _, color, auto, executor, listener ->
            check(auto && !ColorInfo.isTransferHdr(color) && processor == null)
            Processor(executor, listener).also { processor = it }
        }
    }

    fun verify(muxedFrames: Int) {
        check(checkedEncoder)
        frames.verify(muxedFrames)
    }

    private fun checkSource(format: Format): Source {
        check(format.sampleMimeType == MimeTypes.VIDEO_H264 && format.drmInitData == null)
        check(format.width >= format.height && format.height > 0 && format.rotationDegrees == 0)
        check(format.pixelWidthHeightRatio == 1f)
        val info = format.colorInfo
        fun Int?.missing() = this == null || this == Format.NO_VALUE
        check(info?.lumaBitdepth.missing() || info?.lumaBitdepth == 8)
        check(info?.chromaBitdepth.missing() || info?.chromaBitdepth == 8)
        check(info?.colorRange.missing() || info?.colorRange == C.COLOR_RANGE_LIMITED)
        check(info?.colorTransfer.missing() || info?.colorTransfer == C.COLOR_TRANSFER_SDR)
        // The previous RGB round trip interpreted untagged AVC as limited BT.601. Without
        // that conversion both codecs must use the source matrix, including on the Surface.
        val space = if (info?.colorSpace.missing()) {
            // Leave higher resolutions with ambiguous color metadata on the stock renderer.
            check(format.width <= 1280 && format.height <= 720)
            C.COLOR_SPACE_BT601
        } else requireNotNull(info).colorSpace
        check(space == C.COLOR_SPACE_BT601 || space == C.COLOR_SPACE_BT709)
        val current = Source(format.width, format.height, space)
        check(source == null || source == current)
        source = current
        return current
    }

    private inner class Decoders(private val stock: Codec.DecoderFactory) : Codec.DecoderFactory by stock {
        override fun createForVideoDecoding(
            format: Format, outputSurface: Surface, requestSdrToneMapping: Boolean, logSessionId: LogSessionId?
        ): Codec {
            val graph = checkNotNull(processor)
            val clip = graph.clip
            check(!requestSdrToneMapping && outputSurface === graph.output?.surface && outputSurface.isValid)
            val expected = checkSource(format)
            val input = format.buildUpon().setColorInfo(expected.color).build()
            val decoder = stock.createForVideoDecoding(input, outputSurface, false, logSessionId)
            decoderName = decoder.name
            return object : Codec by decoder {
                private var lastFormat: Format? = null

                override fun releaseOutputBuffer(renderPresentationTimeUs: Long) {
                    // A decoder can renegotiate its output mid-clip. Check the actual format
                    // while this buffer is still dequeued, before passing it to the encoder.
                    val decoded = checkNotNull(decoder.outputFormat)
                    if (decoded !== lastFormat) {
                        check(decoded.width == expected.width && decoded.height == expected.height)
                        decoded.colorInfo?.let { c ->
                            check(c.colorSpace == Format.NO_VALUE || c.colorSpace == expected.space)
                            check(c.colorRange == Format.NO_VALUE || c.colorRange == C.COLOR_RANGE_LIMITED)
                            check(c.colorTransfer == Format.NO_VALUE || c.colorTransfer == C.COLOR_TRANSFER_SDR)
                        }
                        lastFormat = decoded
                    }
                    // The asset loader submits local microseconds. Normally GL applies this offset.
                    val ptsUs = frames.submit(clip, renderPresentationTimeUs)
                    decoder.releaseOutputBuffer(ptsUs)
                    graph.submitted(ptsUs)
                }
            }
        }
    }

    private inner class Encoders(private val stock: Codec.EncoderFactory) : Codec.EncoderFactory by stock {
        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
            val expected = checkNotNull(source)
            val input = format.buildUpon().setColorInfo(expected.color).apply {
                if (fastExport) {
                    fastSdBitrate(format.width, format.height, format.frameRate, format.averageBitrate)
                        ?.let { setAverageBitrate(it) }
                }
            }.build()
            val encoder = stock.createForVideoEncoding(input, logSessionId)
            return object : Codec by encoder {
                override fun getOutputFormat(): Format? {
                    val output = encoder.outputFormat ?: return null
                    if (!checkedEncoder) {
                        check(output.width == expected.width && output.height == expected.height)
                        val color = checkNotNull(output.colorInfo)
                        check(color.colorSpace == expected.space && color.colorRange == C.COLOR_RANGE_LIMITED &&
                            color.colorTransfer == C.COLOR_TRANSFER_SDR)
                        checkedEncoder = true
                    }
                    return output
                }

                override fun releaseOutputBuffer(render: Boolean) {
                    val ptsUs = checkNotNull(encoder.outputBufferInfo).presentationTimeUs
                    encoder.releaseOutputBuffer(render)
                    frames.encoded(ptsUs)
                }
            }
        }
    }

    private inner class Processor(
        private val executor: Executor,
        private val listener: VideoFrameProcessor.Listener
    ) : VideoFrameProcessor {
        @Volatile var clip = -1
        @Volatile var output: SurfaceInfo? = null
        @Volatile private var ready: Runnable? = null
        @Volatile private var released = false

        override fun registerInputStream(inputType: Int, format: Format, effects: List<Effect>, offsetToAddUs: Long) {
            val expected = checkNotNull(source)
            check(inputType == VideoFrameProcessor.INPUT_TYPE_SURFACE && effects.isEmpty())
            check(format.width == expected.width && format.height == expected.height && format.rotationDegrees == 0)
            check(format.pixelWidthHeightRatio == 1f && !ColorInfo.isTransferHdr(format.colorInfo))
            clip = frames.begin(offsetToAddUs)
            // SingleInputVideoGraph uses a direct executor to return the encoder surface here.
            executor.execute {
                listener.onInputStreamRegistered(inputType, format, effects)
                listener.onOutputSizeChanged(format.width, format.height)
                if (format.frameRate > 0f) listener.onOutputFrameRateChanged(format.frameRate)
            }
            val target = checkNotNull(output)
            check(target.width == format.width && target.height == format.height && target.surface.isValid)
        }

        override fun setOutputSurfaceInfo(outputSurfaceInfo: SurfaceInfo?) {
            if (outputSurfaceInfo != null) {
                check(outputSurfaceInfo.isEncoderInputSurface && outputSurfaceInfo.orientationDegrees == 0)
            }
            output = outputSurfaceInfo
            if (outputSurfaceInfo != null) ready?.run()
        }

        override fun getInputSurface(): Surface = checkNotNull(output).surface
        override fun setOnInputSurfaceReadyListener(listener: Runnable) {
            ready = listener
            if (output != null) listener.run()
        }

        fun submitted(ptsUs: Long) = executor.execute {
            if (!released) listener.onOutputFrameAvailableForRendering(ptsUs, false)
        }

        // No pending GL textures. Bound outstanding codec frames independently.
        override fun getPendingInputFrameCount() = 0
        override fun registerInputFrame() = !released && frames.hasCapacity()
        override fun signalEndOfInput() {
            frames.end()
            executor.execute { if (!released) listener.onEnded() }
        }

        override fun release() {
            released = true
            ready = null
            output = null // Media3 owns the encoder surface.
        }

        override fun setOnInputFrameProcessedListener(listener: OnInputFrameProcessedListener) = Unit
        override fun queueInputBitmap(inputBitmap: Bitmap, timestampIterator: TimestampIterator) = error("Bitmap input")
        override fun queueInputTexture(textureId: Int, presentationTimeUs: Long) = error("Texture input")
        override fun renderOutputFrame(renderTimeNs: Long) = error("Manual rendering")
        override fun redraw() = error("Redrawing")
        override fun flush() = error("Discontinuous input")
    }
}
