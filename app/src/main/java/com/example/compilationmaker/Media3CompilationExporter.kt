package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Exact-video-boundary production exporter. Video is decoded/re-encoded instead of exposing the
 * previous sync sample as part of a requested clip, while compatible source audio is transmuxed.
 */
@OptIn(UnstableApi::class)
internal class Media3CompilationExporter(context: Context) {
    private val appContext = context.applicationContext

    suspend fun export(
        sourceUri: Uri,
        segments: List<SegmentWindow>,
        output: File,
        route: ExportRoute = ExportRoute.Exact,
        directVideo: Boolean = false,
        routeReason: String? = route.reason,
        scope: String = "composition",
        telemetry: (org.json.JSONObject) -> Unit = {},
        progress: (message: String, percent: Int) -> Unit
    ): org.json.JSONObject {
        require(segments.isNotEmpty()) { "No segments to export" }
        require(segments.all { it.startMs >= 0L && it.endMs > it.startMs }) {
            "Every export segment must have positive duration"
        }
        output.parentFile?.mkdirs()
        if (output.exists() && !output.delete()) {
            throw IllegalStateException("Unable to replace existing output ${output.absolutePath}")
        }

        val mode = route.requestedMode
        val streamCopy = route == ExportRoute.AlignedCopy
        val hybrid = route == ExportRoute.HybridTrim || route == ExportRoute.HybridExact
        val started=android.os.SystemClock.elapsedRealtime()
        fun routeDetails() = org.json.JSONObject().put("directVideo", directVideo).apply {
            routeReason?.let { put("routeReason", it) }
            if (hybrid) put("trimOptimizationEnabled", route == ExportRoute.HybridTrim)
        }
        fun event(kind:String,extra:org.json.JSONObject=org.json.JSONObject()) {
            runCatching { telemetry(extra.put("mode",mode).put("event",kind).put("elapsedMs",android.os.SystemClock.elapsedRealtime()-started)) }
        }
        event("started", routeDetails().put("requestedMode", mode).put("scope", scope))
        val completed = org.json.JSONObject()
        val packets = PacketMetrics()
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var transformer: Transformer? = null
            var progressTicker: Runnable? = null

            fun stopProgressTicker() {
                progressTicker?.let(handler::removeCallbacks)
                progressTicker = null
            }

            fun finishWithFailure(failure: Throwable, cancelTransformer: Boolean) {
                event("failure",org.json.JSONObject().put("errorType",failure.javaClass.simpleName).put("scope",scope))
                stopProgressTicker()
                val activeTransformer = transformer
                transformer = null
                if (cancelTransformer) {
                    runCatching { activeTransformer?.cancel() }
                }
                if (continuation.isActive) {
                    continuation.resumeWithException(failure)
                }
            }

            continuation.invokeOnCancellation {
                event(
                    "cancelled",
                    org.json.JSONObject().put("cancellationOrigin", "export_coroutine").put("scope", scope)
                )
                handler.post {
                    stopProgressTicker()
                    val activeTransformer = transformer
                    transformer = null
                    runCatching { activeTransformer?.cancel() }
                }
            }

            handler.post {
                if (!continuation.isActive) return@post
                try {
                    val editedItems = segments.map { segment ->
                        val clippedMediaItem = MediaItem.Builder()
                            .setUri(sourceUri)
                            .setClippingConfiguration(
                                MediaItem.ClippingConfiguration.Builder()
                                    .setStartPositionMs(segment.startMs)
                                    .setEndPositionMs(segment.endMs)
                                    .setStartsAtKeyFrame(streamCopy)
                                    .build()
                            )
                            .build()
                        EditedMediaItem.Builder(clippedMediaItem).build()
                    }
                    val sequence = EditedMediaItemSequence.withAudioAndVideoFrom(editedItems)
                    val composition = Composition.Builder(sequence)
                        // Every item is a clip of the same source URI, so its AAC samples are compatible.
                        // Only verified sync-aligned windows allow compressed video through.
                        .setTransmuxAudio(true)
                        .setTransmuxVideo(streamCopy)
                        .build()
                    val pipeline = if (directVideo && android.os.Build.VERSION.SDK_INT >= 31) {
                        check(!hybrid && !streamCopy)
                        DirectVideoPipeline(DirectFrameLedger(segments), fastExport = route == ExportRoute.FastExact || route == ExportRoute.HybridDirect)
                    } else null
                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopProgressTicker()
                            transformer = null
                            if (!continuation.isActive) return
                            try {
                                if (android.os.Build.VERSION.SDK_INT >= 31) pipeline?.verify(exportResult.videoFrameCount)
                                val details = routeDetails().put("directVideo", pipeline != null)
                                // Read available public Media3 fields across library versions; absent fields remain absent.
                                for(name in listOf("durationMs","fileSizeBytes","videoFrameCount","averageVideoBitrate","averageAudioBitrate","videoEncoderName","audioEncoderName","videoMimeType","audioMimeType","videoConversionProcess","audioConversionProcess","optimizationResult","width","height","channelCount","sampleRate")) runCatching {
                                    val value=exportResult.javaClass.getField(name).get(exportResult)
                                    if(value!=null) details.put(name,value)
                                }
                                details.put("videoConversionProcess", exportResult.videoConversionProcess)
                                    .put("audioConversionProcess", exportResult.audioConversionProcess)
                                    .put("optimizationResult", exportResult.optimizationResult)
                                packets.report(details, exportResult.videoFrameCount)
                                if (android.os.Build.VERSION.SDK_INT >= 31 && pipeline != null) {
                                    details.put("videoDecoderName", pipeline.decoderName)
                                }
                                ExportTelemetry.annotate(details, mode, scope)
                                val names = details.keys()
                                while (names.hasNext()) {
                                    val key = names.next()
                                    completed.put(key, details.get(key))
                                }
                                event("completed",details)
                                progress("Media3 export complete", 95)
                                continuation.resume(Unit)
                            } catch (failure: Throwable) {
                                continuation.resumeWithException(failure)
                            }
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            finishWithFailure(exportException, cancelTransformer = false)
                        }
                    }
                    val builder = Transformer.Builder(appContext)
                        .setMuxerFactory(packets)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .addListener(listener)
                    // Keep the same single-item start and audio policy for both Hybrid routes.
                    if (route == ExportRoute.HybridTrim) {
                        val method=builder.javaClass.methods.firstOrNull { it.name=="experimentalSetTrimOptimizationEnabled" && it.parameterTypes.size==1 } ?: error("Media3 trim optimization unavailable")
                        method.invoke(builder,true)
                    }
                    if (android.os.Build.VERSION.SDK_INT >= 31) pipeline?.configure(builder, appContext)
                    val activeTransformer=builder.build()
                    transformer = activeTransformer

                    val progressHolder = ProgressHolder()
                    progressTicker = object : Runnable {
                        override fun run() {
                            val currentTransformer = transformer ?: return
                            if (!continuation.isActive) {
                                stopProgressTicker()
                                runCatching { currentTransformer.cancel() }
                                transformer = null
                                return
                            }
                            try {
                                if (currentTransformer.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    val exportPercent = progressHolder.progress.coerceIn(0, 100)
                                    progress(
                                        "Exporting exact clips with Media3 ($exportPercent%)",
                                        (60 + exportPercent * 35 / 100).coerceIn(60, 95)
                                    )
                                }
                                handler.postDelayed(this, 500L)
                            } catch (failure: Throwable) {
                                finishWithFailure(failure, cancelTransformer = true)
                            }
                        }
                    }

                    progress("Starting Media3 exact-boundary export", 60)
                    if(hybrid) activeTransformer.start(editedItems.single(),output.absolutePath)
                    else activeTransformer.start(composition, output.absolutePath)
                    progressTicker?.let(handler::post)
                } catch (failure: Throwable) {
                    finishWithFailure(failure, cancelTransformer = true)
                }
            }
        }
        return completed
    }

    suspend fun concatTransmux(
        clips: List<File>,
        output: File,
        telemetry: (org.json.JSONObject) -> Unit = {},
        progress: (message: String, percent: Int) -> Unit
    ): org.json.JSONObject {
        require(clips.size >= 2) { "At least two clips are required for concat" }
        require(clips.all { it.isFile && it.length() > 0L }) { "Every hybrid clip must be readable" }
        output.parentFile?.mkdirs()
        if (output.exists() && !output.delete()) {
            throw IllegalStateException("Unable to replace existing output ${output.absolutePath}")
        }
        val started = android.os.SystemClock.elapsedRealtime()
        fun event(kind: String, extra: org.json.JSONObject = org.json.JSONObject()) {
            runCatching {
                telemetry(
                    extra.put("mode", "hybrid_concat")
                        .put("event", kind)
                        .put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                )
            }
        }
        event("started", org.json.JSONObject().put("count", clips.size).put("scope", "concat"))
        val completed = org.json.JSONObject()
        val packets = PacketMetrics()
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            var transformer: Transformer? = null
            var progressTicker: Runnable? = null

            fun stopProgressTicker() {
                progressTicker?.let(handler::removeCallbacks)
                progressTicker = null
            }

            fun finishWithFailure(failure: Throwable, cancelTransformer: Boolean) {
                event("failure", org.json.JSONObject().put("errorType", failure.javaClass.simpleName))
                stopProgressTicker()
                val activeTransformer = transformer
                transformer = null
                if (cancelTransformer) runCatching { activeTransformer?.cancel() }
                if (continuation.isActive) continuation.resumeWithException(failure)
            }

            continuation.invokeOnCancellation {
                event("cancelled")
                handler.post {
                    stopProgressTicker()
                    val activeTransformer = transformer
                    transformer = null
                    runCatching { activeTransformer?.cancel() }
                }
            }

            handler.post {
                if (!continuation.isActive) return@post
                try {
                    val editedItems = clips.map { clip ->
                        EditedMediaItem.Builder(
                            MediaItem.Builder().setUri(Uri.fromFile(clip)).build()
                        ).build()
                    }
                    val composition = Composition.Builder(
                        EditedMediaItemSequence.withAudioAndVideoFrom(editedItems)
                    )
                        .setTransmuxAudio(true)
                        .setTransmuxVideo(true)
                        .build()
                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopProgressTicker()
                            transformer = null
                            if (!continuation.isActive) return
                            val details = org.json.JSONObject().put("count", clips.size)
                                .put("videoConversionProcess", exportResult.videoConversionProcess)
                                .put("audioConversionProcess", exportResult.audioConversionProcess)
                                .put("videoEncoderName", exportResult.videoEncoderName)
                                .put("audioEncoderName", exportResult.audioEncoderName)
                                .put("optimizationResult", exportResult.optimizationResult)
                                .put("fileSizeBytes", exportResult.fileSizeBytes)
                            details.put("videoFrameCount", exportResult.videoFrameCount)
                            packets.report(details, exportResult.videoFrameCount)
                            ExportTelemetry.annotate(details, "hybrid_concat", "concat")
                            for (key in details.keys()) completed.put(key, details.get(key))
                            event("completed", details)
                            progress("Hybrid concat complete", 95)
                            continuation.resume(Unit)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            finishWithFailure(exportException, cancelTransformer = false)
                        }
                    }
                    val activeTransformer = Transformer.Builder(appContext)
                        .setMuxerFactory(packets)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .addListener(listener)
                        .build()
                    transformer = activeTransformer
                    val progressHolder = ProgressHolder()
                    progressTicker = object : Runnable {
                        override fun run() {
                            val currentTransformer = transformer ?: return
                            if (!continuation.isActive) {
                                stopProgressTicker()
                                runCatching { currentTransformer.cancel() }
                                transformer = null
                                return
                            }
                            try {
                                if (currentTransformer.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    progress(
                                        "Concatenating hybrid clips (${progressHolder.progress.coerceIn(0, 100)}%)",
                                        90 + progressHolder.progress.coerceIn(0, 100) * 5 / 100
                                    )
                                }
                                handler.postDelayed(this, 500L)
                            } catch (failure: Throwable) {
                                finishWithFailure(failure, cancelTransformer = true)
                            }
                        }
                    }
                    progress("Starting hybrid audio/video concat", 90)
                    activeTransformer.start(composition, output.absolutePath)
                    progressTicker?.let(handler::post)
                } catch (failure: Throwable) {
                    finishWithFailure(failure, cancelTransformer = true)
                }
            }
        }
        return completed
    }
}
