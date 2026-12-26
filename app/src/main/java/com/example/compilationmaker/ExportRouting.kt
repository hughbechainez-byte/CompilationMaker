package com.example.compilationmaker

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Keep the user's request distinct from what is sent to the Transformer. */
internal enum class ExportRoute(val requestedMode: String, val reason: String? = null) {
    Exact("exact"),
    AlignedCopy("stream_copy", "exact_sync_edges"),
    FastExact("stream_copy"),
    HybridTrim("hybrid"),
    HybridDirect("hybrid", "incompatible_trim_prefix"),
    HybridExact("hybrid", "repeated_trim_format_mismatch")
}

internal fun canTryDirectVideo(
    sdk: Int, format: ExportFormat, style: TransitionStyle, merged: List<SegmentWindow>,
    durationMs: Long, fast: Boolean, hybrid: Boolean
): Boolean {
    // Media3 1.9.3 TransformerInternal.clippingRequiresTranscode checks the FIRST item.
    // When the sync probe fails, retain the tested direct path for positive starts.
    return sdk >= 31 && !hybrid && format == ExportFormat.Mp4 && style == TransitionStyle.Instant &&
        merged.size > 1 && durationMs >= 120_000L && (!fast || merged.first().startMs > 0)
}

// At the default 0.14 bits/pixel/frame, fast SD surface encodes lost fine luma
// detail on moving 30 and 60 fps footage. Reserve extra bits only on that path.
internal fun fastSdBitrate(width: Int, height: Int, fps: Float, requested: Int): Int? {
    if (width !in 1..720 || height !in 1..480 || fps !in 24f..60.5f) return null
    return maxOf(requested, (width * height * fps * 0.19).toInt())
}

internal fun wasTrimMismatch(clip: JSONObject): Boolean =
    clip.optString("optimizationResultName") == "failed_format_mismatch" &&
        clip.optString("actualVideoMethod") == "transcoded"

internal fun shouldProbeTrimPrefixes(verified: List<JSONObject>, clipCount: Int): Boolean =
    clipCount > 2 && verified.size == 2 && verified.all(::wasTrimMismatch)

/** Media3 can copy when the first in-cut sample is sync or the sync is within one AAC buffer. */
internal fun needsTrimPrefix(
    startUs: Long, endUs: Long, nextSyncUs: Long, firstInCutUs: Long, audioBufferUs: Long
): Boolean = startUs > 0 && firstInCutUs >= startUs && firstInCutUs < nextSyncUs &&
    nextSyncUs < endUs && nextSyncUs - startUs > audioBufferUs

/**
 * Called once after two verified, incompatible trims from the same input. Only inspect
 * the remaining cuts. A missing/ambiguous seek keeps the normal Hybrid attempt.
 */
internal suspend fun probeTrimPrefixes(
    context: Context, uri: Uri, remaining: List<SegmentWindow>
): Set<SegmentWindow> {
    if (uri.scheme !in setOf("content", "file") || remaining.isEmpty()) return emptySet()
    val coroutine = currentCoroutineContext()
    coroutine.ensureActive()
    return try {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val video = formats.indices.singleOrNull {
                formats[it].getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return emptySet()
            if (formats[video].getString(MediaFormat.KEY_MIME) != "video/avc") return emptySet()
            val audio = formats.filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            val audioBufferUs = if (audio.isEmpty()) 0L else {
                val track = audio.singleOrNull() ?: return emptySet()
                if (track.getString(MediaFormat.KEY_MIME) != "audio/mp4a-latm") return emptySet()
                val rate = track.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (rate <= 0) return emptySet()
                (1_024_000_000L + rate - 1L) / rate
            }
            extractor.selectTrack(video)
            remaining.filterTo(mutableSetOf()) { cut ->
                coroutine.ensureActive()
                val start = Math.multiplyExact(cut.startMs, 1_000L)
                val end = Math.multiplyExact(cut.endMs, 1_000L)
                extractor.seekTo(start, MediaExtractor.SEEK_TO_NEXT_SYNC)
                val next = extractor.sampleTime
                if (extractor.sampleFlags != MediaExtractor.SAMPLE_FLAG_SYNC ||
                    next <= start || next >= end || next - start <= audioBufferUs
                ) return@filterTo false
                extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                if (extractor.sampleFlags != MediaExtractor.SAMPLE_FLAG_SYNC ||
                    extractor.sampleTime !in 0L until start
                ) return@filterTo false
                // Bound long GOPs. Never build an index or decode a frame for this probe.
                repeat(128) {
                    coroutine.ensureActive()
                    if (!extractor.advance()) return@filterTo false
                    val pts = extractor.sampleTime
                    if (pts >= start) return@filterTo extractor.sampleFlags == 0 &&
                        needsTrimPrefix(start, end, next, pts, audioBufferUs)
                }
                false
            }
        } finally {
            extractor.release()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptySet()
    }
}
