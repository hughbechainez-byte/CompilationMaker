package com.example.compilationmaker

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import com.hughbechainez.numberchangedetector.scanner.PtsIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Exact clip window used by CanonicalScannerBridge → Media3 export. */
data class SegmentWindow(val startMs: Long, val endMs: Long)

/** ROI in display-upright percent space (x/y/width/height). */
data class ScanWindow(
    val xPercent: Float,
    val yPercent: Float,
    val widthPercent: Float,
    val heightPercent: Float
)

enum class TransitionStyle(val label: String, val edgePaddingMs: Long, val mergeGapMs: Long) {
    Instant("Instant cuts", 0L, 0L),
    Gradual("Gradual transitions", 3_000L, 2_000L)
}

enum class ExportQuality(val label: String, val preset: String, val crf: Int) {
    Low("Low (faster)", "ultrafast", 32),
    Medium("Medium", "medium", 23),
    High("High (slower)", "slow", 18)
}

enum class ExportFormat(
    val label: String,
    val extension: String,
    val mimeType: String
) {
    Mp4("MP4 (H.264)", "mp4", "video/mp4"),
    Webm("WEBM (VP9)", "webm", "video/webm"),
    Mov("MOV", "mov", "video/quicktime")
}

data class VerifiedCompilationOutput(
    val file: File,
    val uri: String,
    val sizeBytes: Long,
    val durationMs: Long
)

internal data class VerifiedCompilationStructure(
    val file: File,
    val sizeBytes: Long,
    val durationMs: Long
)

/**
 * Thin production engine used by CompilationWorker.
 * Scan path is CanonicalScannerBridge; this class only performs Media3 exact-boundary
 * export + output verification. Legacy visual/OCR scanner code is intentionally absent.
 */
class VideoCompilationEngine(private val context: Context) : AutoCloseable {

    private val tag = "CompilationEngine"

    private class HybridMultiFailure(
        val stage: String,
        val clipIndex: Int?,
        cause: Throwable
    ) : RuntimeException(cause)

    suspend fun renderCompilation(
        sourceUri: Uri,
        segments: List<SegmentWindow>,
        quality: ExportQuality,
        format: ExportFormat,
        transitionStyle: TransitionStyle,
        outputFile: File? = null,
        fastExport: Boolean = false,
        hybridExport: Boolean = false,
        @Suppress("UNUSED_PARAMETER") ptsIndex: PtsIndex? = null,
        exportTelemetry: (org.json.JSONObject) -> Unit = {},
        progress: (String, Int) -> Unit
    ): VerifiedCompilationOutput = withContext(Dispatchers.IO) {
        val safeFormat = if (format == ExportFormat.Webm) ExportFormat.Mp4 else format
        if (segments.isEmpty()) throw IllegalStateException("No segments to assemble")

        val output = outputFile ?: File(
            File(context.filesDir, "compilations").apply { mkdirs() },
            "compilation_${System.currentTimeMillis()}.${safeFormat.extension}"
        )
        output.parentFile?.mkdirs()

        progress("Using ${quality.label} profile with exact semantic cuts", 56)
        progress("Preparing exact Media3 composition", 57)

        val exactSegments = mergeOverlapping(segments.sortedBy { it.startMs })
        val expectedDurationMs = expectedCompilationDurationMs(exactSegments)
        val began = android.os.SystemClock.elapsedRealtime()
        val metrics = org.json.JSONObject()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val report: (org.json.JSONObject) -> Unit = { event ->
            if (event.optString("event") == "started") attempts.incrementAndGet()
            exportTelemetry(event)
        }
        val gops = if ((fastExport || hybridExport) && format == ExportFormat.Mp4 &&
            transitionStyle == TransitionStyle.Instant
        ) planGops(context, sourceUri, exactSegments) else null
        gops?.log(metrics)
        metrics.put("gopProbeMs", android.os.SystemClock.elapsedRealtime() - began)

        fun recordVerified(
            result: org.json.JSONObject,
            counts: ExportTelemetry.ClipCounts,
            inputToOutputVideoMethod: String = result.optString("actualVideoMethod", "unknown")
        ) {
            runCatching {
                report(
                    org.json.JSONObject(result.toString())
                        .put("event", "verified_final_export")
                        .put("scope", "final")
                        .put("lastStageVideoMethod", result.optString("actualVideoMethod", "unknown"))
                        .put("actualVideoMethod", inputToOutputVideoMethod)
                        .put("streamCopyClips", counts.copied)
                        .put("hybridTrimClips", counts.mixed)
                        .apply {
                            for (key in metrics.keys()) put(key, metrics.get(key))
                            attributeVideo(inputToOutputVideoMethod, expectedDurationMs)
                            put("videoEncoderAcceleration", codecAcceleration(optString("videoEncoderName")))
                            put("videoDecoderAcceleration", codecAcceleration(optString("videoDecoderName")))
                            put("exportAttempts", attempts.get())
                            put("totalExportMs", android.os.SystemClock.elapsedRealtime() - began)
                        }
                )
            }
        }
        AppLog.i(
            context,
            tag,
            "[export] exporter=media3-transformer style=${transitionStyle.label} " +
                "segments=${exactSegments.size} expectedDurationMs=$expectedDurationMs"
        )

        // A confirmed incompatible prefix on this source/configuration makes repeated
        // prefix renders wasteful. Keep the existing Hybrid policy on any uncertainty.
        val prefix = if (hybridExport && android.os.Build.VERSION.SDK_INT >= 31) gops?.trimProbe() else null
        val hybridDirect = prefix != null && incompatiblePrefix(
            sourceUri, exactSegments, prefix, metrics, report
        )
        if (hybridExport && exactSegments.size == 1) {
            try {
                val details = Media3CompilationExporter(context).export(sourceUri,exactSegments,output,route=ExportRoute.HybridTrim,telemetry=report,progress=progress)
                val candidate=verifyCompilationOutput(output)
                check(kotlin.math.abs(candidate.durationMs-expectedDurationMs)<=2_000L)
                recordVerified(details, ExportTelemetry.directCounts(details, exactSegments.size))
                return@withContext candidate
            } catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
            catch(failure:Exception) { report(org.json.JSONObject().put("mode","hybrid").put("event","fallback").put("errorType",failure.javaClass.simpleName)); progress("Hybrid trim unavailable; using exact export",57) }
        } else if (hybridExport && !hybridDirect) {
            val jobs = planHybridConcat(exactSegments)
                ?: error("Hybrid multi-clip export requires at least two valid segments")
            val tempDir = File(
                context.cacheDir,
                "hybrid-clips/${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
            ).apply { mkdirs() }
            val tempFiles = jobs.map { File(tempDir, it.fileName) }
            val clipDetails = mutableListOf<org.json.JSONObject>()
            var trimBypasses = emptySet<SegmentWindow>()
            var lastHybridProgress = 57
            fun showHybridProgress(message: String, percent: Int) {
                val monotonic = percent.coerceAtLeast(lastHybridProgress).coerceIn(0, 100)
                lastHybridProgress = monotonic
                progress(message, monotonic)
            }
            fun cleanupHybridOutput() {
                runCatching { tempDir.deleteRecursively() }
                if (output.exists()) runCatching { output.delete() }
            }
            try {
                jobs.forEachIndexed { index, job ->
                    report(
                        org.json.JSONObject()
                            .put("mode", "hybrid")
                            .put("event", "hybrid_clip_started")
                            .put("index", index)
                            .put("count", jobs.size)
                            .put("startMs", job.segment.startMs)
                            .put("endMs", job.segment.endMs)
                    )
                    try {
                        val base = 60 + (index * 30 / jobs.size)
                        val span = maxOf(1, 30 / jobs.size)
                        val bypass = job.segment in trimBypasses
                        val trimDetails = Media3CompilationExporter(context).export(
                            sourceUri,
                            listOf(job.segment),
                            tempFiles[index],
                            route = if (bypass) ExportRoute.HybridExact else ExportRoute.HybridTrim,
                            scope = "clip",
                            telemetry = report
                        ) { message, exporterPercent ->
                            showHybridProgress(
                                "Hybrid clip ${index + 1}/${jobs.size}: $message",
                                base + exporterPercent * span / 100
                            )
                        }
                        verifyIntermediateCompilation(tempFiles[index])
                        clipDetails += trimDetails
                        // A format mismatch already rendered a full clip in Media3. Keep that
                        // verified result and skip only proven non-sync prefixes later in this job.
                        if (shouldProbeTrimPrefixes(clipDetails, jobs.size)) {
                            trimBypasses = probeTrimPrefixes(context, sourceUri, exactSegments.drop(2))
                        } else if (trimDetails.optString("actualVideoMethod") != "transcoded" ||
                            (!bypass && !wasTrimMismatch(trimDetails))
                        ) {
                            trimBypasses = emptySet()
                        }
                        report(
                            org.json.JSONObject()
                                .put("mode", "hybrid")
                                .put("actualVideoMethod", trimDetails.optString("actualVideoMethod", "unknown"))
                                .put("trimOptimizationEnabled", !bypass)
                                .put("event", "hybrid_trim_clip_completed")
                                .put("index", index)
                                .put("count", jobs.size)
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        throw HybridMultiFailure("clip", index, failure)
                    }
                    report(
                        org.json.JSONObject()
                            .put("mode", "hybrid")
                            .put("event", "hybrid_clip_completed")
                            .put("index", index)
                            .put("count", jobs.size)
                            .put("bytes", tempFiles[index].length())
                    )
                }

                val concatDetails = try {
                    Media3CompilationExporter(context).concatTransmux(
                        tempFiles,
                        output,
                        telemetry = report
                    ) { message, percent ->
                        showHybridProgress(message, 90 + percent * 5 / 100)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw HybridMultiFailure("concat", null, failure)
                }

                val candidate = try {
                    verifyCompilationOutput(output)
                } catch (failure: Exception) {
                    throw HybridMultiFailure("duration", null, failure)
                }
                if (kotlin.math.abs(candidate.durationMs - expectedDurationMs) > 2_000L) {
                    throw HybridMultiFailure(
                        "duration",
                        null,
                        IllegalStateException(
                            "Hybrid concat duration ${candidate.durationMs}ms differs from " +
                                "${expectedDurationMs}ms"
                        )
                    )
                }
                report(
                    org.json.JSONObject()
                        .put("mode", "hybrid")
                        .put("event", "hybrid_concat_completed")
                        .put("count", jobs.size)
                )
                recordVerified(
                    concatDetails
                        .put("hybridTrimBypasses", clipDetails.count { !it.optBoolean("trimOptimizationEnabled", true) })
                        .put("hybridFormatMismatches", clipDetails.count(::wasTrimMismatch)),
                    ExportTelemetry.concatCounts(concatDetails, clipDetails),
                    ExportTelemetry.concatOutcome(concatDetails, clipDetails)
                )
                tempDir.deleteRecursively()
                return@withContext candidate
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                cleanupHybridOutput()
                throw cancelled
            } catch (failure: HybridMultiFailure) {
                cleanupHybridOutput()
                val fallback = org.json.JSONObject()
                    .put("mode", "hybrid")
                    .put("event", "hybrid_multi_fallback")
                    .put("stage", failure.stage)
                    .put("errorType", failure.cause?.javaClass?.simpleName ?: failure.javaClass.simpleName)
                failure.clipIndex?.let { fallback.put("index", it) }
                report(fallback)
                showHybridProgress("Hybrid multi-clip unavailable; using exact export", 57)
            } catch (failure: Exception) {
                cleanupHybridOutput()
                report(
                    org.json.JSONObject()
                        .put("mode", "hybrid")
                        .put("event", "hybrid_multi_fallback")
                        .put("stage", "concat")
                        .put("errorType", failure.javaClass.simpleName)
                )
                showHybridProgress("Hybrid multi-clip unavailable; using exact export", 57)
            }
        }
        val tryDirect = hybridDirect || (fastExport && !hybridExport &&
            gops?.allowShortDirect(android.os.Build.VERSION.SDK_INT) == true) || canTryDirectVideo(
            android.os.Build.VERSION.SDK_INT, format, transitionStyle, exactSegments,
            expectedDurationMs, fastExport, hybridExport
        )
        val copyProbe = when {
            !fastExport -> null
            hybridExport || format != ExportFormat.Mp4 || transitionStyle != TransitionStyle.Instant ->
                AlignedVideoCopy.Probe("unsupported_copy_settings")
            else -> AlignedVideoCopy.probe(context, sourceUri, exactSegments)
        }
        var fastReason = copyProbe?.reason
        val copyPlan = copyProbe?.plan
        if (copyPlan != null) {
            try {
                val details = Media3CompilationExporter(context).export(
                    sourceUri, exactSegments, output, route = ExportRoute.AlignedCopy,
                    telemetry = report, progress = progress
                )
                val candidate = verifyCompilationOutput(output)
                check(AlignedVideoCopy.verify(
                    copyPlan, output, candidate.durationMs,
                    details.optString("actualVideoMethod"), details.optString("actualAudioMethod")
                )) { "Stream copy did not preserve the planned joins or tracks" }
                recordVerified(details, ExportTelemetry.directCounts(details, exactSegments.size))
                return@withContext candidate
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                fastReason = "aligned_copy_failed"
                report(org.json.JSONObject().put("mode", "stream_copy").put("event", "fallback")
                    .put("routeReason", fastReason).put("errorType", failure.javaClass.simpleName))
                progress("Stream copy unavailable, retrying exact export", 57)
            }
        }
        val reuse = if (!fastExport && !hybridExport && format == ExportFormat.Mp4 &&
            exactSegments.size > 1 && expectedDurationMs >= 120_000L
        ) {
            val key = buildString {
                append(quality.name).append('/').append(format.name).append('/').append(transitionStyle.name)
                for (segment in exactSegments) append('/').append(segment.startMs).append('-').append(segment.endMs)
            }
            VerifiedExportReuse.prepare(context, sourceUri, key)
        } else null
        if (reuse != null && reuse.tryCopy(output)) {
            val copy = try {
                verifyCompilationOutput(output).also {
                    check(kotlin.math.abs(it.durationMs - expectedDurationMs) <= 2_000L)
                    check(reuse.record(it))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                output.delete()
                throw cancelled
            } catch (_: Exception) {
                output.delete()
                null
            }
            if (copy != null) {
                recordVerified(
                    org.json.JSONObject().put("mode", "exact").put("actualVideoMethod", "verified_reuse"),
                    ExportTelemetry.ClipCounts()
                )
                progress("Verified previous compilation for these exact clips", 94)
                return@withContext copy
            }
        }
        val exactRoute = when {
            hybridDirect -> ExportRoute.HybridDirect
            fastExport -> ExportRoute.FastExact
            else -> ExportRoute.Exact
        }
        suspend fun renderExact(directVideo: Boolean): Pair<org.json.JSONObject, VerifiedCompilationOutput> {
            val details = Media3CompilationExporter(context).export(
                sourceUri, exactSegments, output, route = exactRoute, directVideo = directVideo,
                routeReason = exactRoute.reason ?: fastReason,
                telemetry = report, progress = progress
            )
            val result = verifyCompilationOutput(output)
            val delta = kotlin.math.abs(result.durationMs - expectedDurationMs)
            check(delta <= 2_000L) {
                "Export duration ${result.durationMs}ms differs from exact clip plan ${expectedDurationMs}ms by ${delta}ms"
            }
            return details to result
        }

        val (exactDetails, verified) = if (tryDirect) {
            try {
                renderExact(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                runCatching {
                    report(org.json.JSONObject().put("event", "direct_video_fallback")
                        .put("mode", exactRoute.requestedMode).put("errorType", failure.javaClass.simpleName))
                }
                AppLog.i(context, tag, "[export] Direct video unavailable: ${failure.javaClass.simpleName}")
                progress("Retrying exact export with standard video processing", 57)
                // A new exporter replaces any partial file. Only record a verified result.
                renderExact(false)
            }
        } else {
            renderExact(false)
        }
        reuse?.record(verified)
        recordVerified(exactDetails, ExportTelemetry.directCounts(exactDetails, exactSegments.size))
        progress("Compilation ready to save", 94)
        verified
    }

    private suspend fun incompatiblePrefix(
        sourceUri: Uri, windows: List<SegmentWindow>, prefix: SegmentWindow,
        metrics: org.json.JSONObject, report: (org.json.JSONObject) -> Unit
    ): Boolean {
        val began = android.os.SystemClock.elapsedRealtime()
        val dir = File(context.cacheDir, "trim-probes")
        var temp: File? = null
        try {
            // Preserve every potential copy. Do not infer other clips from a single seek.
            if (!probeTrimPrefixes(context, sourceUri, windows).containsAll(windows)) return false
            dir.mkdirs()
            val cutoff = System.currentTimeMillis() - 86_400_000L
            dir.listFiles()?.filter { it.isFile && it.lastModified() in 1L..cutoff }?.forEach { it.delete() }
            val file = File.createTempFile("prefix-", ".mp4", dir)
            temp = file
            val result = Media3CompilationExporter(context).export(
                sourceUri, listOf(prefix), file, route = ExportRoute.HybridExact,
                routeReason = "check_trim_format", scope = "codec_probe", telemetry = report
            ) { _, _ -> }
            val duration = verifyIntermediateCompilation(file).durationMs
            if (kotlin.math.abs(duration - (prefix.endMs - prefix.startMs)) > 50L ||
                result.optString("actualVideoMethod") != "transcoded" ||
                result.optString("videoEncoderName").isBlank()
            ) return false
            val differences = edgeMismatches(context, sourceUri, file)
            metrics.put("trimMismatchFields", org.json.JSONArray(differences))
            // Limit the decision to this render, and only act on bitstream incompatibility.
            return differences.any { it == "csd-0" || it == "csd-1" }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            metrics.put("trimProbeError", failure.javaClass.simpleName)
            return false
        } finally {
            temp?.delete()
            metrics.put("trimProbeMs", android.os.SystemClock.elapsedRealtime() - began)
        }
    }

    suspend fun verifyCompilationOutput(output: File): VerifiedCompilationOutput =
        verifyCompilationOutput(output, null)

    internal suspend fun verifyCompilationOutput(
        output: File,
        metadata: OutputMetadataCapture?
    ): VerifiedCompilationOutput = withContext(Dispatchers.IO) {
        val structure = verifyCompilationStructure(output, metadata)

        val readableUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.updateprovider",
            output
        )
        context.contentResolver.openInputStream(readableUri).use { input ->
            if (input == null || input.read() < 0) {
                throw IllegalStateException("Exported compilation URI cannot be opened")
            }
        }

        VerifiedCompilationOutput(
            file = structure.file,
            uri = readableUri.toString(),
            sizeBytes = structure.sizeBytes,
            durationMs = structure.durationMs
        )
    }

    /**
     * Validates a private intermediate clip without requiring the final FileProvider URI.
     * Keep this seam off the final acceptance path until the AAC alignment gate is landed.
     */
    internal suspend fun verifyIntermediateCompilation(output: File): VerifiedCompilationStructure =
        verifyCompilationStructure(output)

    private suspend fun verifyCompilationStructure(
        output: File,
        metadata: OutputMetadataCapture? = null
    ): VerifiedCompilationStructure = withContext(Dispatchers.IO) {
        if (!output.exists() || !output.isFile || !output.canRead() || output.length() <= 0L) {
            throw IllegalStateException("Exported compilation was not written successfully")
        }
        output.inputStream().use { input ->
            if (input.read() < 0) throw IllegalStateException("Exported compilation cannot be opened")
        }

        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        val durationMs = try {
            retriever.setDataSource(output.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            extractor.setDataSource(output.absolutePath)
            val hasVideo = (0 until extractor.trackCount).any { trackIndex ->
                extractor.getTrackFormat(trackIndex).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            if (!hasVideo) throw IllegalStateException("Exported compilation has no video track")
            if (duration <= 0L) throw IllegalStateException("Exported compilation has no readable duration")
            metadata?.collect(retriever, extractor)
            duration
        } finally {
            runCatching { retriever.release() }
            runCatching { extractor.release() }
        }

        VerifiedCompilationStructure(
            file = output,
            sizeBytes = output.length(),
            durationMs = durationMs
        )
    }

    override fun close() = Unit

    private fun mergeOverlapping(input: List<SegmentWindow>): List<SegmentWindow> {
        if (input.isEmpty()) return emptyList()
        val sorted = input.sortedBy { it.startMs }
        val merged = ArrayList<SegmentWindow>()
        var current = sorted.first()
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.startMs <= current.endMs) {
                current = SegmentWindow(current.startMs, maxOf(current.endMs, next.endMs))
            } else {
                merged += current
                current = next
            }
        }
        merged += current
        return merged
    }
}
