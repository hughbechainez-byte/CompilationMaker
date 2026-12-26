package com.example.compilationmaker

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.DefaultMuxer
import java.nio.ByteBuffer
import org.json.JSONObject

/** Count compressed payload submitted to the stock MP4 muxer, excluding file overhead.
 * Media3 can abandon a partial trim and open a new muxer. Only retain the final attempt.
 */
@OptIn(UnstableApi::class)
internal class PacketMetrics(
    private val stock: Muxer.Factory = DefaultMuxer.Factory()
) : Muxer.Factory by stock {
    private var frames = 0
    private var bytes = 0L

    override fun create(path: String): Muxer {
        val target = stock.create(path)
        frames = 0
        bytes = 0
        return object : Muxer by target {
            private var video = -1
            override fun addTrack(format: Format): Int {
                val id = target.addTrack(format)
                if (MimeTypes.isVideo(format.sampleMimeType)) video = id
                return id
            }

            override fun writeSampleData(trackId: Int, buffer: ByteBuffer, info: BufferInfo) {
                target.writeSampleData(trackId, buffer, info)
                if (trackId == video && info.size > 0) {
                    frames++
                    bytes += info.size
                }
            }
        }
    }

    fun report(details: JSONObject, count: Int) {
        if (frames > 0 && frames == count) {
            details.put("muxedVideoPackets", frames).put("muxedVideoBytes", bytes)
        }
    }
}

/** Attribute the final payload to the original input, never to the last concat hop.
 * Keep genuinely mixed or unknown outputs unattributed until measured span by span.
 */
internal fun JSONObject.attributeVideo(method: String, durationMs: Long) {
    if (method != "copy" && method != "transcoded") return
    val copy = method == "copy"
    val durationUs = durationMs * 1_000L
    put("copiedVideoDurationUs", if (copy) durationUs else 0L)
    put("encodedVideoDurationUs", if (copy) 0L else durationUs)
    for (unit in listOf("Packets", "Bytes")) {
        val amount = optLong("muxedVideo$unit", -1)
        if (amount <= 0L) continue
        put("copiedVideo$unit", if (copy) amount else 0L)
        put("encodedVideo$unit", if (copy) 0L else amount)
    }
}
