package com.example.compilationmaker

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.OpenableColumns
import com.hughbechainez.numberchangedetector.scanner.ScanSourceException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private fun JSONObject.readContainer(r: MediaMetadataRetriever, bytes: Long?) {
    val keys = mapOf(
        "durationMs" to MediaMetadataRetriever.METADATA_KEY_DURATION,
        "width" to MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
        "height" to MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT,
        "rotation" to MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
        "reportedBitrateBps" to MediaMetadataRetriever.METADATA_KEY_BITRATE,
        "frameRate" to MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE,
        "videoFrameCount" to MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT
    )
    for ((name, key) in keys) {
        r.extractMetadata(key)?.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { put(name, it) }
    }
    val duration = optDouble("durationMs", 0.0)
    if (bytes != null && bytes > 0 && duration > 0) put("averageContainerBitrateBps", bytes * 8000.0 / duration)
    put("mime", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
}

private fun JSONObject.readTracks(extractor: MediaExtractor) {
    val tracks = JSONArray()
    for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val track = JSONObject().put("mime", format.getString(MediaFormat.KEY_MIME))
        for (key in listOf("width","height","frame-rate","bitrate","sample-rate","channel-count","profile","level","color-standard","color-range","color-transfer")) {
            if (format.containsKey(key)) runCatching { track.put(key, format.getInteger(key)) }
        }
        tracks.put(track)
    }
    put("tracks", tracks)
}

/** Job-local snapshot. The verifier retains ownership of both native handles. */
internal class OutputMetadataCapture(private val bytes: Long) {
    var metadata: JSONObject? = null
        private set
    var elapsedMs = 0L
        private set

    fun collect(retriever: MediaMetadataRetriever, extractor: MediaExtractor) {
        val start = SystemClock.elapsedRealtime()
        metadata = runCatching {
            JSONObject().put("bytes", bytes).apply {
                readContainer(retriever, bytes)
                readTracks(extractor)
            }
        }.getOrNull()
        elapsedMs = SystemClock.elapsedRealtime() - start
    }
}

/** Best-effort diagnostic telemetry; never changes scan or export decisions. */
internal class PerformanceBenchmark(private val context: Context,private val id: String,profile: String,indexed: Boolean,fast: Boolean) {
    private val start=SystemClock.elapsedRealtime()
    private val cpuStart=Process.getElapsedCpuTime()
    private val data=JSONObject().put("benchmarkSchema",3).put("schema2Compatible",true).put("version",BuildConfig.VERSION_NAME).put("jobId",id).put("versionCode",BuildConfig.VERSION_CODE).put("buildType",BuildConfig.BUILD_TYPE).put("processCpuScope","process").put("profile",profile).put("indexedRefinement",indexed).put("fastExportRequested",fast).put("startedAt",System.currentTimeMillis())
    private val attempts=JSONArray()
    private val snapshots=JSONArray()
    private val sequenceAtStart=jobSequence.incrementAndGet()
    private val activeAtStart=active.incrementAndGet()
    private var queued=0L
    private var exporting=0L
    private var verifyStarted=0L
    private var saveStarted=0L
    private var saved=false
    private var verifiedOutputDurationForHistory: Long? = null
    var success=false
    init {
        safely {
            data.put("device",JSONObject().put("manufacturer",Build.MANUFACTURER).put("model",Build.MODEL)
                .put("androidApi",Build.VERSION.SDK_INT).put("androidRelease",Build.VERSION.RELEASE)
                .put("cpuCores",Runtime.getRuntime().availableProcessors()).put("abi",Build.SUPPORTED_ABIS.firstOrNull())
                .put("heapLimitBytes",Runtime.getRuntime().maxMemory()))
            snapshot("start")
        }
    }
    private inline fun safely(block:()->Unit){runCatching(block)}
    private fun snapshot(stage:String)=safely {
        val memory=ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        val power=context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val battery=context.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val runtime=Runtime.getRuntime()
        snapshots.put(JSONObject().put("stage",stage).put("elapsedMs",SystemClock.elapsedRealtime()-start)
            .put("activeCompilationJobs",active.get()).put("processCpuMsSinceStart",Process.getElapsedCpuTime()-cpuStart)
            .put("availableSystemMemoryBytes",memory.availMem).put("totalSystemMemoryBytes",memory.totalMem)
            .put("lowMemory",memory.lowMemory).put("javaHeapUsedBytes",runtime.totalMemory()-runtime.freeMemory())
            .put("nativeHeapAllocatedBytes",Debug.getNativeHeapAllocatedSize()).put("freeAppStorageBytes",context.filesDir.usableSpace)
            .put("powerSaveMode",power.isPowerSaveMode).put("screenInteractive",power.isInteractive)
            .put("thermalStatus",if(Build.VERSION.SDK_INT>=29) power.currentThermalStatus else JSONObject.NULL)
            .put("batteryTemperatureTenthsC",battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,-1))
            .put("batteryLevel",battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1))
            .put("batteryScale",battery?.getIntExtra(BatteryManager.EXTRA_SCALE,-1))
            .put("chargingSource",battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED,0)))
    }
    private fun media(uri:Uri,bytes:Long?):JSONObject {
        val result=JSONObject()
        safely { if(bytes!=null && bytes>=0) result.put("bytes",bytes) }
        safely {
            val r=MediaMetadataRetriever()
            try {
                r.setDataSource(context,uri)
                result.readContainer(r, bytes)
            } finally { r.release() }
        }
        safely {
            val extractor=MediaExtractor()
            try {
                extractor.setDataSource(context,uri,null)
                result.readTracks(extractor)
            } finally { extractor.release() }
        }
        return result
    }
    fun configure(source:Uri,interval:Long,hybrid:Boolean,quality:String,format:String,style:String,roi:String?,batch:Boolean,refinementLimit:Int?,batchId:String?)=safely {
        data.put("checkpointIntervalMs",interval).put("hybridExportRequested",hybrid).put("quality",quality).put("format",format)
            .put("transitionStyle",style).put("batch",batch).put("batchId",batchId).put("refinementLaneLimit",refinementLimit)
            .put("activeJobsAtStart",activeAtStart).put("roiSettings",roi)
        val profile = canonicalProfileFor(interval, data.optString("profile"))
        data.put("effectiveIndexedRefinement", indexedRefinementEnabled(profile, data.optBoolean("indexedRefinement")))
        var bytes:Long?=null
        var modified:Long?=null
        runCatching {
            context.contentResolver.query(source,null,null,null,null)?.use { cursor ->
                if(cursor.moveToFirst()) {
                    val size=cursor.getColumnIndex(OpenableColumns.SIZE)
                    if(size>=0 && !cursor.isNull(size)) bytes=cursor.getLong(size)
                    val date=cursor.getColumnIndex("date_modified")
                    if(date>=0 && !cursor.isNull(date)) modified=cursor.getLong(date)
                }
            }
        }
        // Correlation token, not a content checksum. No source filename, URI or path in reports.
        val token=MessageDigest.getInstance("SHA-256").digest("$source|$bytes|$modified".toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        data.put("sourceCorrelationId",token).put("source",media(source,bytes))
        data.put("preScanTelemetryMs",SystemClock.elapsedRealtime()-start)
    }
    fun reusePolicy(roi: ScanWindow): VerifiedScanReuse.Policy? {
        val source = data.optJSONObject("source") ?: return null
        return VerifiedScanReuse.Policy(
            roi, source.optLong("durationMs"), source.optInt("rotation", -1), BuildConfig.VERSION_CODE,
            data.optLong("checkpointIntervalMs"), data.optString("profile"), data.optBoolean("effectiveIndexedRefinement")
        )
    }

    fun scanCache(ticket: VerifiedScanReuse.Ticket?) = safely {
        data.put("reusedScan", ticket?.used == true)
        if (ticket != null) {
            data.put("scanCacheLookupMs", ticket.lookupMs)
            data.put("scanCacheCommitMs", ticket.commitMs)
            data.put("scanCacheRecorded", ticket.recorded)
        }
    }

    fun scanStarted() = safely {
        LocalPerformanceHistory(context).markScanAttempted(data.optString("profile"))
    }
    fun scannerDiagnostics(): JSONObject? = data.optJSONObject("scannerDiagnostics")
    fun scanFinished(path: String?, timing: BatchPipeline.ScanTiming? = null)=safely {
        timing?.let {
            data.put("batchScanWorkMs", it.elapsedMs).put("scanDuringRenderMs", it.duringRenderMs)
        }
        data.put("scanAndRefineMs",SystemClock.elapsedRealtime()-start-data.optLong("preScanTelemetryMs"))
        if(!path.isNullOrBlank()) {
            val report=JSONObject(File(path).readText())
            for(key in listOf("metrics","warnings","wallClockScanMs","ocrCallCount","coarseSampleCount","acceptedTransitions","rejectedCandidates","fallbackUsed","videoDurationMs","effectiveProfileLabel","decodedFrameCount","reusedRoiCount","requestedCheckpointIntervalMs","effectiveCheckpointIntervalMs","scannerVersion")) if(report.has(key)) data.put(if(key=="metrics") "scannerMetrics" else key,report.get(key))
            report.optJSONObject("metrics")?.optJSONObject("diagnostics")?.let { data.put("scannerDiagnostics", it) }
            if (report.has("noResultReason")) data.put("noResultReason", report.getString("noResultReason"))
        }
        snapshot("scanFinished")
    }
    fun plan(windows:List<SegmentWindow>,candidates:Int,confirmed:Int,provisional:Int,rejected:Int,fallback:Boolean)=safely {
        val duration=windows.sumOf { it.endMs-it.startMs }
        data.put("clipCount",windows.size).put("plannedOutputDurationMs",duration)
            .put("candidateCount",candidates).put("confirmedTransitions",confirmed).put("provisionalTransitions",provisional)
            .put("rejectedTransitions",rejected).put("fallbackUsed",fallback)
            .put("clipWindows",JSONArray().apply { windows.forEach { put(JSONObject().put("startMs",it.startMs).put("endMs",it.endMs)) } })
    }
    fun exportQueued(){queued=SystemClock.elapsedRealtime();snapshot("exportQueued")}
    fun exportStarted(){exporting=SystemClock.elapsedRealtime();safely { data.put("exportQueueMs",exporting-queued) };snapshot("exportStarted")}
    fun exportEvent(event:JSONObject)=safely { attempts.put(event) }
    fun reusedOutput() = data.optJSONObject("finalExport")?.optString("actualVideoMethod") == "verified_reuse"
    fun exportFinished(output:VerifiedCompilationOutput)=safely {
        val finalExport = ExportTelemetry.verifiedFinal(attempts)
        if (finalExport != null) data.put("finalExport", finalExport)
        data.put("exportMs",SystemClock.elapsedRealtime()-exporting).put("outputBytes",output.sizeBytes)
            .put("outputDurationMs",output.durationMs)
            .put("outputDurationDeltaMs",output.durationMs-data.optLong("plannedOutputDurationMs"))
            .put("streamCopyClips", finalExport?.optInt("streamCopyClips") ?: 0)
            .put("hybridTrimClips", finalExport?.optInt("hybridTrimClips") ?: 0)
        snapshot("exportFinished")
    }
    fun verificationStarted(){verifyStarted=SystemClock.elapsedRealtime()}
    fun verificationFinished(output: VerifiedCompilationOutput, capture: OutputMetadataCapture) = safely {
        if (verifyStarted > 0 && output.durationMs > 0 && output.sizeBytes > 0) {
            verifiedOutputDurationForHistory = output.durationMs
        }
        // Keep verification and metadata timings disjoint even though the reads now overlap the verification stage.
        val begun = SystemClock.elapsedRealtime()
        data.put("verificationMs", (begun - verifyStarted - capture.elapsedMs).coerceAtLeast(0L))
        val metadata = capture.metadata?.takeIf { it.optLong("bytes") == output.sizeBytes }
        data.put("output", metadata ?: media(Uri.fromFile(output.file), output.sizeBytes))
        data.put("outputMetadataReused", metadata != null)
        data.put("outputMetadataTelemetryMs", capture.elapsedMs + (SystemClock.elapsedRealtime() - begun))
        snapshot("verified")
    }
    fun savingStarted(){saveStarted=SystemClock.elapsedRealtime()}
    fun savingFinished(status:String)=safely { data.put("completionAutomationMs",SystemClock.elapsedRealtime()-saveStarted).put("completionStatus",status) }
    fun terminal(
        outcome: String, stage: String? = null, error: Throwable? = null,
        stopReasonCode: Int? = null
    ) = safely {
        data.put("outcome",outcome).put("terminalStage",stage).put("errorType",error?.javaClass?.simpleName)
        if (error is ScanSourceException) {
            data.put("sourceOpenIssue", error.issue.name).put("sourceOpenAttempts", error.attempts)
                .put("sourceOpenCause", error.cause?.javaClass?.simpleName)
        }
        if (outcome == "cancelled") {
            data.put("cancellationOrigin", cancellationOriginForStopReason(stopReasonCode))
                .put("cancellationScope", "job")
                .put("workManagerStopReason", stopReasonCode ?: JSONObject.NULL)
        }
    }
    private fun saveLocalHistory() {
        // Confirmed, verified output only: preview/provisional, cancellation, and failure don't rank.
        if (!success || data.optString("outcome") != "SUCCEEDED" || data.optString("terminalStage") != "completed") return
        // Retain this run in the raw benchmark without ranking a file copy as an encode.
        if (data.optBoolean("reusedScan") || reusedOutput()) return
        val verifiedDuration = verifiedOutputDurationForHistory ?: return
        val scan = data.optLong("scanAndRefineMs")
        val export = data.optLong("exportMs")
        if (scan <= 0 || export <= 0 || exporting <= 0 || data.optLong("clipCount") <= 0L) return
        val source = data.optJSONObject("source")
        val tracks = source?.optJSONArray("tracks")
        val knownTracks = (0 until (tracks?.length() ?: 0)).mapNotNull { tracks?.optJSONObject(it) }
        val video = knownTracks.firstOrNull { it.optString("mime").startsWith("video/") }
        val audio = knownTracks.firstOrNull { it.optString("mime").startsWith("audio/") }
        val duration = source?.optLong("durationMs")?.takeIf { it > 0 }
            ?: data.optLong("videoDurationMs").takeIf { it > 0 }
        val fps = video?.optDouble("frame-rate")?.takeIf { it.isFinite() && it > 0 }
            ?: source?.optDouble("frameRate")?.takeIf { it.isFinite() && it > 0 }
            ?: if (duration != null) source?.optDouble("videoFrameCount")?.takeIf { it > 0 }?.times(1000)?.div(duration) else null
        val workload = PerformanceWorkload(
            PerformanceHistoryBuckets.inputDuration(duration),
            PerformanceHistoryBuckets.resolution(
                video?.optLong("width")?.takeIf { it > 0 } ?: source?.optLong("width"),
                video?.optLong("height")?.takeIf { it > 0 } ?: source?.optLong("height")
            ), PerformanceHistoryBuckets.frameRate(fps),
            LocalPerformanceHistory.videoCodec(video?.optString("mime")),
            LocalPerformanceHistory.audioCodec(audio?.optString("mime") ?: if (video != null) "none" else null),
            data.optString("quality").takeIf { it.isNotEmpty() }, data.optString("format").takeIf { it.isNotEmpty() },
            data.optString("transitionStyle").takeIf { it.isNotEmpty() },
            data.optBoolean("indexedRefinement"), data.optBoolean("fastExportRequested"), data.optBoolean("hybridExportRequested"),
            PerformanceHistoryBuckets.clipDuration(data.optLong("plannedOutputDurationMs").takeIf { it > 0 }),
            PerformanceHistoryBuckets.clipCount(data.optLong("clipCount").takeIf { it > 0 }),
            duration,
            parseSavedArea(data.optString("roiSettings"))?.let(PerformanceHistoryBuckets::roiKey),
        )
        LocalPerformanceHistory(context).record(
            PerformanceHistoryEntry(id, data.optString("profile"), workload, scan, export, scan + export,
                data.optJSONObject("finalExport")?.optString("actualVideoMethod"), BuildConfig.VERSION_CODE, System.currentTimeMillis(),
                outputDurationMs = verifiedDuration, batch = data.optBoolean("batch"),
                refinementLaneLimit = data.optInt("refinementLaneLimit", -1).takeIf { it > 0 },
                concurrentJobsAtStart = maxOf(activeAtStart, if (jobSequence.get() != sequenceAtStart) 2 else 1)
            )
        )
    }

    fun save(){
        if(saved)return
        saved=true
        val elapsed=SystemClock.elapsedRealtime()-start
        try {
            safely { saveLocalHistory() }
            safely {
                snapshot("end")
                data.put("totalMs",elapsed).put("success",success).put("finishedAt",System.currentTimeMillis())
                    .put("processCpuMs",Process.getElapsedCpuTime()-cpuStart).put("exportAttempts",attempts).put("resourceSnapshots",snapshots)
                val duration=data.optLong("videoDurationMs")
                val scan=data.optLong("scanAndRefineMs")
                if (duration > 0 && scan > 0 && !data.optBoolean("reusedScan")) {
                    data.put("scanThroughput", duration.toDouble() / scan)
                }
                if(duration>0 && elapsed>0) data.put("endToEndThroughput",duration.toDouble()/elapsed)
                val dir=File(context.filesDir,"benchmarks").apply{mkdirs()}
                val target=File(dir,"${System.currentTimeMillis()}-${id}.json")
                val temp=File(dir,".${target.name}.tmp")
                temp.writeText(data.toString(2));check(temp.renameTo(target))
            }
        } finally { active.decrementAndGet() }
    }
    companion object {
        private val active=AtomicInteger()
        private val jobSequence=AtomicLong()
    }
}
