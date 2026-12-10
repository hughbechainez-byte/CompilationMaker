package com.hughbechainez.numberchangedetector.scanner
import android.content.Context
import android.net.Uri
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Experimental persistent byte-buffer decoder. Only exact timestamp matches are accepted. */
internal class PersistentCodecSampler(context:Context,uri:Uri):AutoCloseable {
    private val extractor=MediaExtractor()
    private val codec:MediaCodec
    init {
        var created:MediaCodec?=null
        try {
            extractor.setDataSource(context,uri,null)
            val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/")==true }
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            created=MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            created.configure(format,null,null,0)
            created.start()
            codec=created
        } catch(e:Exception) { runCatching { created?.release() };extractor.release();throw e }
    }
    suspend fun frame(ms:Long,width:Int,height:Int):FrameSample? {
        codec.flush()
        extractor.seekTo(ms*1000,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val info=MediaCodec.BufferInfo()
        var eos=false
        val deadline=SystemClock.elapsedRealtime()+2500
        while(SystemClock.elapsedRealtime()<deadline) {
            currentCoroutineContext().ensureActive()
            if(!eos) {
                val i=codec.dequeueInputBuffer(1000)
                if(i>=0) {
                    val buffer=requireNotNull(codec.getInputBuffer(i));buffer.clear()
                    val size=extractor.readSampleData(buffer,0)
                    if(size<0) { codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);eos=true }
                    else { codec.queueInputBuffer(i,0,size,extractor.sampleTime,0);extractor.advance() }
                }
            }
            val out=codec.dequeueOutputBuffer(info,1000)
            if(out>=0) {
                try {
                    if(info.size>0 && info.presentationTimeUs/1000==ms) {
                        val image=codec.getOutputImage(out) ?: return null
                        image.use { img ->
                            val crop=img.cropRect
                            val planes=img.planes
                            val pixels=IntArray(width*height)
                            for(y in 0 until height) for(x in 0 until width) {
                                val sx=crop.left+x*crop.width()/width
                                val sy=crop.top+y*crop.height()/height
                                fun sample(p:Int,xx:Int,yy:Int):Int { val plane=planes[p];return plane.buffer.get(plane.buffer.position()+yy*plane.rowStride+xx*plane.pixelStride).toInt() and 255 }
                                val yy=(sample(0,sx,sy)-16).coerceAtLeast(0)
                                val u=sample(1,sx/2,sy/2)-128
                                val v=sample(2,sx/2,sy/2)-128
                                val r=((298*yy+409*v+128) shr 8).coerceIn(0,255)
                                val g=((298*yy-100*u-208*v+128) shr 8).coerceIn(0,255)
                                val b=((298*yy+516*u+128) shr 8).coerceIn(0,255)
                                pixels[y*width+x]=(255 shl 24) or (r shl 16) or (g shl 8) or b
                            }
                            return FrameSample(ms,info.presentationTimeUs/1000,Bitmap.createBitmap(pixels,width,height,Bitmap.Config.ARGB_8888),provider="mediaCodec",codecAttempted=true)
                        }
                    }
                    if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM !=0) return null
                    if(info.presentationTimeUs/1000>ms) return null
                } finally { codec.releaseOutputBuffer(out,false) }
            }
        }
        return null
    }
    override fun close(){try { codec.release() } finally { extractor.release() }}
}
