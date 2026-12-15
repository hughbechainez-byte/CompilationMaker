package com.example.compilationmaker

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import com.hughbechainez.numberchangedetector.scanner.buildPtsIndex
import com.hughbechainez.numberchangedetector.scanner.PtsIndex
import com.hughbechainez.numberchangedetector.scanner.clipEdgesAreSync
import kotlinx.coroutines.Dispatchers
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
        ptsIndex: PtsIndex? = null,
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
        fun recordVerified(
            result: org.json.JSONObject,
            counts: ExportTelemetry.ClipCounts,
            inputToOutputVideoMethod: String = result.optString("actualVideoMethod", "unknown")
        ) {
            runCatching {
                exportTelemetry(
                    org.json.JSONObject(result.toString())
                        .put("event", "verified_final_export")
                        .put("scope", "final")
                        .put("lastStageVideoMethod", result.optString("actualVideoMethod", "unknown"))
                        .put("actualVideoMethod", inputToOutputVideoMethod)
                        .put("streamCopyClips", counts.copied)
                        .put("hybridTrimClips", counts.mixed)
                )
            }
        }
        AppLog.i(
            context,
            tag,
            "[export] exporter=media3-transformer style=${transitionStyle.label} " +
                "segments=${exactSegments.size} expectedDurationMs=$expectedDurationMs"
        )

        if (hybridExport && exactSegments.size == 1) {
            try {
                val details = Media3CompilationExporter(context).export(sourceUri,exactSegments,output,hybrid=true,telemetry=exportTelemetry,progress=progress)
                val candidate=verifyCompilationOutput(output)
                check(kotlin.math.abs(candidate.durationMs-expectedDurationMs)<=2_000L)
                recordVerified(details, ExportTelemetry.directCounts(details, exactSegments.size))
                return@withContext candidate
            } catch(cancelled:kotlinx.coroutines.CancellationException) { throw cancelled }
            catch(failure:Exception) { exportTelemetry(org.json.JSONObject().put("mode","hybrid").put("event","fallback").put("errorType",failure.javaClass.simpleName)); progress("Hybrid trim unavailable; using exact export",57) }
        } else if (hybridExport) {
            val exportPtsIndex = if (exactSegments.size > 1 && ptsIndex == null) {
                val build = buildPtsIndex(context, sourceUri)
                if (build.index != null) {
                    exportTelemetry(
                        org.json.JSONObject()
                            .put("mode", "hybrid")
                            .put("event", "pts_index_built")
                            .put("buildMs", build.buildMs)
                            .put("samples", build.samples)
                            .put("keyframes", build.keyframes)
                            .put("complete", build.complete)
                    )
                } else {
                    exportTelemetry(
                        org.json.JSONObject()
                            .put("mode", "hybrid")
                            .put("event", "pts_index_skipped")
                            .put("errorType", build.errorType ?: "unknown")
                    )
                }
                build.index
            } else {
                ptsIndex
            }
            val jobs = planHybridConcat(exactSegments)
                ?: error("Hybrid multi-clip export requires at least two valid segments")
            val tempDir = File(
                context.cacheDir,
                "hybrid-clips/${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
            ).apply { mkdirs() }
            val tempFiles = jobs.map { File(tempDir, it.fileName) }
            val clipDetails = mutableListOf<org.json.JSONObject>()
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
                    exportTelemetry(
                        org.json.JSONObject()
                            .put("mode", "hybrid")
                            .put("event", "hybrid_clip_started")
                            .put("index", index)
                            .put("count", jobs.size)
                            .put("startMs", job.segment.startMs)
                            .put("endMs", job.segment.endMs)
                    )
                    var streamCopied = false
                    val edgesAreSync = exportPtsIndex?.let {
                        clipEdgesAreSync(it, job.segment.startMs, job.segment.endMs)
                    } == true
                    if (edgesAreSync) {
                        try {
                            val copyDetails = Media3CompilationExporter(context).export(
                                sourceUri,
                                listOf(job.segment),
                                tempFiles[index],
                                streamCopy = true,
                                scope = "clip",
                                telemetry = exportTelemetry
                            ) { message, exporterPercent ->
                                showHybridProgress(
                                    "Stream-copy clip ${index + 1}/${jobs.size}: $message",
                                    60 + (index * 30 / jobs.size) + exporterPercent * maxOf(1, 30 / jobs.size) / 100
                                )
                            }
                            val streamCopyCandidate = verifyCompilationOutput(tempFiles[index])
                            check(kotlin.math.abs(streamCopyCandidate.durationMs - (job.segment.endMs - job.segment.startMs)) <= 2_000L) {
                                "Stream-copy clip ${index + 1} duration mismatch"
                            }
                            streamCopied = true
                            clipDetails += copyDetails
                            val actualVideoMethod = copyDetails.optString("actualVideoMethod", "unknown")
                            exportTelemetry(
                                org.json.JSONObject()
                                    .put("mode", "stream_copy")
                                    .put("event", if (actualVideoMethod == "copy") "stream_copy_clip_completed" else "stream_copy_clip_method_mismatch")
                                    .put("index", index)
                                    .put("count", jobs.size)
                                    .put("actualVideoMethod", actualVideoMethod)
                                    .put("videoEncoderName", copyDetails.optString("videoEncoderName"))
                                    .put("videoConversionProcessName", copyDetails.optString("videoConversionProcessName"))
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            runCatching { tempFiles[index].delete() }
                            exportTelemetry(
                                org.json.JSONObject()
                                    .put("mode", "stream_copy")
                                    .put("event", "stream_copy_clip_fallback")
                                    .put("index", index)
                                    .put("errorType", failure.javaClass.simpleName)
                            )
                        }
                    }
                    if (!streamCopied) {
                        try {
                            val base = 60 + (index * 30 / jobs.size)
                            val span = maxOf(1, 30 / jobs.size)
                            val trimDetails = Media3CompilationExporter(context).export(
                                sourceUri,
                                listOf(job.segment),
                                tempFiles[index],
                                hybrid = true,
                                scope = "clip",
                                telemetry = exportTelemetry
                            ) { message, exporterPercent ->
                                showHybridProgress(
                                    "Hybrid clip ${index + 1}/${jobs.size}: $message",
                                    base + exporterPercent * span / 100
                                )
                            }
                            check(tempFiles[index].isFile && tempFiles[index].length() > 0L) {
                                "Hybrid clip ${index + 1} was not written"
                            }
                            clipDetails += trimDetails
                            exportTelemetry(
                                org.json.JSONObject()
                                    .put("mode", "hybrid")
                                    .put("actualVideoMethod", trimDetails.optString("actualVideoMethod", "unknown"))
                                    .put("event", "hybrid_trim_clip_completed")
                                    .put("index", index)
                                    .put("count", jobs.size)
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            throw HybridMultiFailure("clip", index, failure)
                        }
                    }
                    exportTelemetry(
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
                        telemetry = exportTelemetry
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
                exportTelemetry(
                    org.json.JSONObject()
                        .put("mode", "hybrid")
                        .put("event", "hybrid_concat_completed")
                        .put("count", jobs.size)
                )
                recordVerified(
                    concatDetails,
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
                exportTelemetry(fallback)
                showHybridProgress("Hybrid multi-clip unavailable; using exact export", 57)
            } catch (failure: Exception) {
                cleanupHybridOutput()
                exportTelemetry(
                    org.json.JSONObject()
                        .put("mode", "hybrid")
                        .put("event", "hybrid_multi_fallback")
                        .put("stage", "concat")
                        .put("errorType", failure.javaClass.simpleName)
                )
                showHybridProgress("Hybrid multi-clip unavailable; using exact export", 57)
            }
        }
        if (fastExport) {
            try {
                val details = Media3CompilationExporter(context).export(sourceUri,exactSegments,output,streamCopy=true,telemetry=exportTelemetry,progress=progress)
                val candidate = verifyCompilationOutput(output)
                check(kotlin.math.abs(candidate.durationMs-expectedDurationMs)<=2_000L) { "Stream copy duration mismatch" }
                recordVerified(details, ExportTelemetry.directCounts(details, exactSegments.size))
                return@withContext candidate
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { exportTelemetry(org.json.JSONObject().put("mode","stream_copy").put("event","fallback").put("errorType",failure.javaClass.simpleName)); progress("Stream copy unavailable; falling back to exact export",57) }
        }
        val exactDetails = Media3CompilationExporter(context).export(sourceUri, exactSegments, output, telemetry=exportTelemetry) { message, percent ->
            progress(message, percent)
        }

        val verified = verifyCompilationOutput(output)
        val durationDeltaMs = kotlin.math.abs(verified.durationMs - expectedDurationMs)
        check(durationDeltaMs <= 2_000L) {
            "Export duration ${verified.durationMs}ms differs from exact clip plan ${expectedDurationMs}ms by ${durationDeltaMs}ms"
        }
        recordVerified(exactDetails, ExportTelemetry.directCounts(exactDetails, exactSegments.size))
        progress("Compilation ready to save", 94)
        verified
    }

    suspend fun verifyCompilationOutput(output: File): VerifiedCompilationOutput = withContext(Dispatchers.IO) {
        val structure = verifyCompilationStructure(output)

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

    private suspend fun verifyCompilationStructure(output: File): VerifiedCompilationStructure = withContext(Dispatchers.IO) {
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
