package com.example.compilationmaker
import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
internal class PerformanceBenchmark(private val context: Context,private val id: String,profile: String,indexed: Boolean,fast: Boolean) {
    private val start=SystemClock.elapsedRealtime()
    private val data=JSONObject().put("version",BuildConfig.VERSION_NAME).put("profile",profile).put("indexedRefinement",indexed).put("fastExportRequested",fast).put("startedAt",System.currentTimeMillis())
    private var queued=0L
    private var exporting=0L
    var success=false
    fun scanFinished(path: String?) {
        data.put("scanAndRefineMs",SystemClock.elapsedRealtime()-start)
        runCatching { if(!path.isNullOrBlank()) {
            val report=JSONObject(File(path).readText())
            report.optJSONObject("metrics")?.let { data.put("scannerMetrics",it) }
            report.optJSONArray("warnings")?.let { data.put("warnings",it) }
            for(key in listOf("wallClockScanMs","ocrCallCount","coarseSampleCount","acceptedTransitions","rejectedCandidates","fallbackUsed","videoDurationMs","effectiveProfileLabel","decodedFrameCount","reusedRoiCount")) if(report.has(key)) data.put(key,report.get(key))
        } }
    }
    fun exportQueued(){queued=SystemClock.elapsedRealtime()}
    fun exportStarted(){exporting=SystemClock.elapsedRealtime();data.put("exportQueueMs",exporting-queued)}
    fun exportFinished(bytes:Long){data.put("exportMs",SystemClock.elapsedRealtime()-exporting).put("outputBytes",bytes)}
    fun save(){
        data.put("totalMs",SystemClock.elapsedRealtime()-start).put("success",success)
        if(android.os.Build.VERSION.SDK_INT>=29) data.put("thermalStatusAtEnd",(context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus)
        val dir=File(context.filesDir,"benchmarks").apply{mkdirs()}
        File(dir,"${System.currentTimeMillis()}-${id}.json").writeText(data.toString(2))
    }
}
