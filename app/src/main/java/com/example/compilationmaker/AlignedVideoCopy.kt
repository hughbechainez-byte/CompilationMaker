package com.example.compilationmaker

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Fast export never moves a cut. Require complete GOPs and check the first packet of every join. */
internal object AlignedVideoCopy {
    data class Tracks(val width: Int, val height: Int, val rate: Int?, val channels: Int?)
    data class Plan(val tracks: Tracks, val joins: Map<Long, ByteBuffer>, val durationMs: Long)
    data class Probe(val reason: String, val plan: Plan? = null)

    /** Timestamps are microseconds throughout the probe. A rounded millisecond index is insufficient. */
    fun plan(cuts: List<SegmentWindow>, tracks: Tracks, syncPacket: (Long) -> ByteBuffer?): Probe {
        if (cuts.isEmpty()) return Probe("no_cuts")
        var offsetUs = 0L
        var previousEnd = -1L
        val joins = linkedMapOf<Long, ByteBuffer>()
        for (cut in cuts) {
            if (cut.startMs <= previousEnd || cut.endMs <= cut.startMs || cut.endMs > Long.MAX_VALUE / 1000) {
                return Probe("invalid_cut_window")
            }
            val startUs = cut.startMs * 1000
            val endUs = cut.endMs * 1000
            joins[offsetUs] = syncPacket(startUs) ?: return Probe("start_not_exact_sync")
            if (syncPacket(endUs) == null) return Probe("end_not_exact_sync")
            offsetUs += endUs - startUs
            previousEnd = cut.endMs
        }
        return Probe("exact_sync_edges", Plan(tracks, joins, offsetUs / 1000))
    }

    fun matches(
        plan: Plan, tracks: Tracks, durationMs: Long, videoMethod: String, audioMethod: String,
        syncPacket: (Long) -> ByteBuffer?
    ): Boolean = tracks == plan.tracks && videoMethod == "copy" &&
        audioMethod == (if (tracks.rate == null) "na" else "transmuxed") &&
        durationMs > 0 && kotlin.math.abs(durationMs - plan.durationMs) <= 50 &&
        plan.joins.all { (timeUs, packet) -> syncPacket(timeUs) == packet }

    suspend fun probe(context: Context, uri: Uri, cuts: List<SegmentWindow>): Probe {
        if (uri.scheme != "content" && uri.scheme != "file") return Probe("unsupported_source")
        return inspect({ setDataSource(context, uri, null) }) { tracks, packet ->
            plan(cuts, tracks, packet)
        } ?: Probe("unsupported_tracks_or_seek")
    }

    suspend fun verify(
        plan: Plan, file: File, durationMs: Long, videoMethod: String, audioMethod: String
    ): Boolean = inspect({ setDataSource(file.absolutePath) }) { tracks, packet ->
        matches(plan, tracks, durationMs, videoMethod, audioMethod, packet)
    } == true

    // Seek only to the requested edges. Stop at the first miss, without decoding or indexing the source.
    private suspend fun <T> inspect(
        open: MediaExtractor.() -> Unit, block: (Tracks, (Long) -> ByteBuffer?) -> T
    ): T? {
        val coroutine = currentCoroutineContext()
        coroutine.ensureActive()
        return try {
            val extractor = MediaExtractor()
            try {
                extractor.open()
                val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                val video = formats.indices.singleOrNull {
                    formats[it].getString(MediaFormat.KEY_MIME) == "video/avc"
                } ?: return null
                val picture = formats[video]
                val audio = formats.filterIndexed { i, _ -> i != video }
                if (audio.size > 1 || audio.any { it.getString(MediaFormat.KEY_MIME) != "audio/mp4a-latm" }) return null
                if (picture.containsKey(MediaFormat.KEY_ROTATION) && picture.getInteger(MediaFormat.KEY_ROTATION) != 0) return null
                val tracks = Tracks(
                    picture.getInteger(MediaFormat.KEY_WIDTH), picture.getInteger(MediaFormat.KEY_HEIGHT),
                    audio.firstOrNull()?.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                    audio.firstOrNull()?.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                )
                if (tracks.width <= 0 || tracks.height <= 0 || (tracks.rate ?: 1) <= 0 || (tracks.channels ?: 1) <= 0) return null
                extractor.selectTrack(video)
                // Allocate only on a confirmed sync sample. Oversized or unreadable packets fall back.
                val buffer by lazy { ByteBuffer.allocate(1024 * 1024) }
                val digest by lazy { MessageDigest.getInstance("SHA-256") }
                block(tracks) packet@{ us ->
                    coroutine.ensureActive()
                    extractor.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    if (extractor.sampleTime != us || extractor.sampleFlags != MediaExtractor.SAMPLE_FLAG_SYNC) return@packet null
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size !in 1..buffer.capacity()) return@packet null
                    buffer.position(0)
                    buffer.limit(size)
                    digest.update(buffer)
                    ByteBuffer.wrap(digest.digest())
                }
            } finally {
                extractor.release()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            coroutine.ensureActive()
            null
        }
    }
}
