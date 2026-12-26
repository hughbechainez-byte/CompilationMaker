package com.example.compilationmaker

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.math.abs

/**
 * Only accept complete, non-reordered AVC interiors. The source determines all times,
 * the encoded files supply only edge video, and AAC always comes from the source.
 * Nothing reaches the final path before the packet-by-packet readback succeeds.
 */
internal object GopSplice {
    private const val MAX_PACKETS = 200_000
    private const val MAX_SAMPLE_BYTES = 2 * 1024 * 1024

    internal class Ledger {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val bytes = ByteArray(5)
        private var times = LongArray(256)
        var count = 0
            private set
        var size = 0L
            private set
        private var read = 0
        private var verifiedTime = -1L
        val last get() = if (count == 0) -1L else times[count - 1]

        private fun update(hash: MessageDigest, packet: ByteBuffer, sync: Boolean) {
            val length = packet.remaining()
            check(length > 0)
            for (i in 0..3) bytes[i] = (length ushr (8 * i)).toByte()
            bytes[4] = if (sync) 1 else 0
            hash.update(bytes)
            val position = packet.position()
            hash.update(packet)
            packet.position(position)
        }

        fun append(pts: Long, packet: ByteBuffer, sync: Boolean) {
            check(pts > last && count < MAX_PACKETS)
            if (count == times.size) times = times.copyOf(minOf(MAX_PACKETS, count * 2))
            times[count++] = pts
            size += packet.remaining()
            update(digest, packet, sync)
        }

        private val actual = MessageDigest.getInstance("SHA-256")
        fun verify(pts: Long, packet: ByteBuffer, sync: Boolean) {
            check(read < count && pts > verifiedTime && abs(pts - times[read]) <= 32L)
            read++
            verifiedTime = pts
            update(actual, packet, sync)
        }

        fun finish() {
            check(count > 0 && read == count && actual.digest().contentEquals(digest.digest()))
        }
    }

    private fun MediaExtractor.read(buffer: ByteBuffer) {
        buffer.clear()
        val length = readSampleData(buffer, 0)
        check(length in 1..buffer.capacity())
        buffer.position(0)
        buffer.limit(length)
    }

    private fun MediaExtractor.videoIndex() = (0 until trackCount).single {
        getTrackFormat(it).getString("mime") == "video/avc"
    }

    private fun MediaExtractor.optionalAudio(video: Int): Int? {
        check(trackCount in 1..2)
        if (trackCount == 1) return null
        val audio = 1 - video
        val format = getTrackFormat(audio)
        check(format.getString("mime") == "audio/mp4a-latm")
        check(format.getInteger("sample-rate") in 8_000..96_000 && format.getInteger("channel-count") in 1..2)
        return audio
    }

    /**
     * Instrumentation only. Stop at the first format mismatch. Even a bit-exact mux
     * must still pass decoded join and listening tests before enabling it in the app.
     */
    suspend fun exercise(
        context: Context, source: Uri, plan: GopPlan, engine: VideoCompilationEngine
    ): JSONObject {
        require(plan.candidate() == "eligible")
        val dir = File(context.cacheDir, "qa-gop-${java.util.UUID.randomUUID()}")
        check(dir.mkdir())
        try {
            val edges = linkedMapOf<SegmentWindow, File>()
            for (window in plan.windows) {
                for (piece in checkNotNull(window.pieces()).filterNot { it.copy }) {
                    val file = File(dir, "edge-${edges.size}.mp4")
                    val details = Media3CompilationExporter(context).export(
                        source, listOf(piece.range), file, route = ExportRoute.FastExact,
                        scope = "qa_edge"
                    ) { _, _ -> }
                    check(details.getString("actualVideoMethod") == "transcoded")
                    engine.verifyIntermediateCompilation(file)
                    val fields = edgeMismatches(context, source, file)
                    if (fields.isNotEmpty()) return JSONObject().put("rejected", org.json.JSONArray(fields))
                    edges[piece.range] = file
                }
            }
            val result = File(dir, "splice.mp4")
            val report = mux(context, source, result, plan, edges)
            check(abs(engine.verifyIntermediateCompilation(result).durationMs - plan.durationUs / 1000L) <= 50L)
            return report
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun mux(
        context: Context, sourceUri: Uri, output: File, plan: GopPlan, edges: Map<SegmentWindow, File>
    ): JSONObject {
        require(plan.candidate() == "eligible")
        val coroutine = currentCoroutineContext()
        val video = Ledger()
        val audio = Ledger()
        val packet = ByteBuffer.allocateDirect(MAX_SAMPLE_BYTES)
        val info = MediaCodec.BufferInfo()
        var copiedBytes = 0L
        var copiedFrames = 0
        val source = MediaExtractor()
        try {
            source.setDataSource(context, sourceUri, null)
            val vi = source.videoIndex()
            val ai = source.optionalAudio(vi)
            val picture = source.getTrackFormat(vi)
            val sound = ai?.let(source::getTrackFormat)
            val audioStep = sound?.let { 1_024_000_000L / it.getInteger("sample-rate") } ?: 0L
            source.selectTrack(vi)
            ai?.let(source::selectTrack)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val outputVideo = muxer.addTrack(picture)
                val outputAudio = sound?.let(muxer::addTrack)
                muxer.start()
                var offsetUs = 0L
                for (window in plan.windows) {
                    coroutine.ensureActive()
                    source.seekTo(window.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var firstAudio = true
                    var lastSourceVideo = -1L
                    for (piece in checkNotNull(window.pieces())) {
                        val startUs = piece.range.startMs * 1000L
                        val endUs = piece.range.endMs * 1000L
                        var firstPicture = true
                        val edge = if (piece.copy) null else MediaExtractor()
                        try {
                            if (edge != null) {
                                edge.setDataSource(edges.getValue(piece.range).absolutePath)
                                val index = edge.videoIndex()
                                check(mismatchFields(picture, edge.getTrackFormat(index)).isEmpty())
                                edge.selectTrack(index)
                            }
                            while (source.sampleTrackIndex >= 0 && source.sampleTime < endUs) {
                                coroutine.ensureActive()
                                val sourceUs = source.sampleTime
                                val isVideo = source.sampleTrackIndex == vi
                                if (isVideo) {
                                    check(sourceUs > lastSourceVideo)
                                    lastSourceVideo = sourceUs
                                }
                                if (sourceUs >= startUs) {
                                    val pts = offsetUs + sourceUs - window.startUs
                                    val reader = if (isVideo && edge != null) edge else source
                                    if (reader === edge) check(edge.sampleTime >= 0 && abs(edge.sampleTime - (sourceUs - startUs)) <= 32)
                                    val flags = reader.sampleFlags
                                    check(flags == 0 || flags == MediaExtractor.SAMPLE_FLAG_SYNC)
                                    val sync = flags == MediaExtractor.SAMPLE_FLAG_SYNC
                                    reader.read(packet)
                                    val track = if (isVideo) {
                                        if (firstPicture) {
                                            check(sync && sourceUs - startUs < 100_000L)
                                            if (piece.copy) check(sourceUs == startUs)
                                            firstPicture = false
                                        }
                                        video.append(pts, packet, sync)
                                        if (piece.copy) {
                                            copiedFrames++
                                            copiedBytes += packet.remaining()
                                        }
                                        outputVideo
                                    } else {
                                        check(source.sampleTrackIndex == ai)
                                        if (firstAudio) check(sourceUs - window.startUs <= audioStep + 32)
                                        if (audio.count > 0) check(pts - audio.last <= audioStep * 2 + 64)
                                        firstAudio = false
                                        audio.append(pts, packet, true)
                                        checkNotNull(outputAudio)
                                    }
                                    info.set(0, packet.remaining(), pts, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                                    muxer.writeSampleData(track, packet, info)
                                    if (isVideo) edge?.advance()
                                }
                                if (!source.advance()) break
                            }
                            check(!firstPicture && (edge == null || edge.sampleTrackIndex == -1))
                        } finally {
                            edge?.release()
                        }
                    }
                    offsetUs += window.endUs - window.startUs
                    check(offsetUs - video.last in 1..100_000L)
                    if (ai != null) check(!firstAudio && offsetUs - audio.last in 1..(audioStep + 32))
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
            val result = MediaExtractor()
            try {
                result.setDataSource(output.absolutePath)
                val resultVideo = result.videoIndex()
                val resultAudio = result.optionalAudio(resultVideo)
                check(mismatchFields(picture, result.getTrackFormat(resultVideo)).isEmpty())
                check((ai == null) == (resultAudio == null))
                if (resultAudio != null) {
                    val track = result.getTrackFormat(resultAudio)
                    check(track.getInteger("sample-rate") == checkNotNull(sound).getInteger("sample-rate"))
                    check(track.getInteger("channel-count") == sound.getInteger("channel-count"))
                    check(track.getByteBuffer("csd-0") == sound.getByteBuffer("csd-0"))
                    result.selectTrack(resultAudio)
                }
                result.selectTrack(resultVideo)
                while (result.sampleTrackIndex >= 0) {
                    coroutine.ensureActive()
                    result.read(packet)
                    if (result.sampleTrackIndex == resultVideo) {
                        video.verify(result.sampleTime, packet, result.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
                    } else {
                        check(result.sampleTrackIndex == resultAudio)
                        audio.verify(result.sampleTime, packet, true)
                    }
                    if (!result.advance()) break
                }
                video.finish()
                if (resultAudio != null) audio.finish()
            } finally {
                result.release()
            }
        } finally {
            source.release()
        }
        return JSONObject().put("videoFrameCount", video.count).put("copiedVideoPackets", copiedFrames)
            .put("encodedVideoPackets", video.count - copiedFrames).put("copiedVideoBytes", copiedBytes)
            .put("encodedVideoBytes", video.size - copiedBytes).put("copiedAudioPackets", audio.count)
            .put("copiedAudioBytes", audio.size).put("copiedVideoDurationUs", plan.interiorUs)
            .put("encodedVideoDurationUs", plan.durationUs - plan.interiorUs)
            .put("actualAudioMethod", if (audio.count == 0) "na" else "transmuxed")
    }
}
