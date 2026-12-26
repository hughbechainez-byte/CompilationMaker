package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class BatchItem(val id: UUID, val uri: String, val name: String, val path: String)

internal data class BatchPlan(val id: String, val items: List<BatchItem>, val area: String, val profile: String,
                              val quality: Int, val format: Int, val style: Int, val continuous: Boolean = true, val parallelism: Int = 2, val indexedRefinement: Boolean = false, val fastExport: Boolean = false, val hybridExport: Boolean = false) {
    val laneCount get() = parallelism.coerceIn(1, 2).coerceAtMost(items.size.coerceAtLeast(1))
    val workName get() = "compilation_batch_$id"
    val workerId: UUID get() = UUID.nameUUIDFromBytes(workName.toByteArray(Charsets.UTF_8))

    fun json() = JSONObject().put("id", id).put("area", area).put("profile", profile)
        .put("quality",quality).put("format",format).put("style",style).put("continuous",continuous).put("parallelism",parallelism).put("indexedRefinement",indexedRefinement).put("fastExport",fastExport).put("hybridExport",hybridExport).put("items", JSONArray().apply {
            items.forEach { put(JSONObject().put("id",it.id.toString()).put("uri",it.uri).put("name",it.name).put("path",it.path)) }
        }).toString()

    companion object {
        fun parse(raw: String): BatchPlan {
            val j = JSONObject(raw)
            val rows = j.getJSONArray("items")
            val items = (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                BatchItem(UUID.fromString(row.getString("id")),row.getString("uri"),row.getString("name"),row.getString("path"))
            }
            return BatchPlan(j.getString("id"),items,j.getString("area"),j.getString("profile"),
                j.getInt("quality"),j.getInt("format"),j.getInt("style"),j.optBoolean("continuous",false),j.optInt("parallelism",1).coerceIn(1,2),j.optBoolean("indexedRefinement"),j.optBoolean("fastExport"),j.optBoolean("hybridExport"))
        }
    }
}

internal enum class BatchOutcome { SAVED, NO_MATCHES, FAILED, CANCELLED }
internal data class BatchResult(val outcome: BatchOutcome, val detail: String, val checkScanArea: Boolean = false)
internal data class ItemProgress(val percent: Int, val result: BatchResult? = null)
// A WorkManager observer can race a worker between checking the result and writing
// a synthetic cancellation. Completed work is authoritative, including no matches.
internal fun resolveBatchResult(prior: BatchResult?, candidate: BatchResult, observer: Boolean): BatchResult =
    if (prior != null && (observer || prior.outcome == BatchOutcome.SAVED || prior.outcome == BatchOutcome.NO_MATCHES))
        prior else candidate

/** WorkManager clears progress on retry. Preserve the last displayed percent until a result exists. */
internal class BatchProgressFloor {
    private val observed = mutableMapOf<UUID, Int>()
    fun progress(id: UUID, percent: Int, result: BatchResult? = null): ItemProgress {
        if (result != null) {
            observed.remove(id)
            return ItemProgress(100, result)
        }
        val current = maxOf(observed[id] ?: 0, percent.coerceIn(0, 99))
        if (current > 0) observed[id] = current
        return ItemProgress(current)
    }
}

internal data class LiveBatchItem(val id: UUID, val percent: Int, val phase: String)
internal fun encodeLiveBatchItems(items: List<LiveBatchItem>): String = JSONArray().apply {
    items.forEach { put(JSONObject().put("id",it.id.toString()).put("percent",it.percent.coerceIn(0,99)).put("phase",it.phase)) }
}.toString()
internal fun decodeLiveBatchItems(raw: String?): List<LiveBatchItem> = runCatching {
    val rows = JSONArray(raw ?: "[]")
    (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        LiveBatchItem(UUID.fromString(row.getString("id")),row.getInt("percent").coerceIn(0,99),row.getString("phase"))
    }
}.getOrDefault(emptyList())
internal fun parallelBatchPercent(total: Int, finished: Int, active: List<LiveBatchItem>): Int =
    if (total <= 0) 0 else ((finished.toLong() * 100 + active.sumOf { it.percent.coerceIn(0,99).toLong() }) / total).toInt().coerceIn(0,100)
internal fun batchPercent(items: List<ItemProgress>): Int {
    if (items.isEmpty()) return 0
    return (items.sumOf { if (it.result != null) 100L else it.percent.coerceIn(0,99).toLong() } / items.size).toInt()
}

internal fun sourceDisplayName(context: Context, uri: Uri): String = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Video"

internal class BatchQueue(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("batch_queue", Context.MODE_PRIVATE)
    private val manager = WorkManager.getInstance(context.applicationContext)
    private val display = BatchProgressFloor()

    fun focused(): BatchPlan? = prefs.getString("focused",null)?.let { id -> plan(id) }
    fun leaveResults() { prefs.edit().remove("focused").apply() }
    fun history(): List<BatchPlan> = prefs.all.keys.filter { it.startsWith("plan:") }.sortedDescending()
        .mapNotNull { plan(it.removePrefix("plan:")) }
    fun plan(id: String) = prefs.getString("plan:$id",null)?.let(BatchPlan::parse)

    fun remember(plan: BatchPlan) {
        check(prefs.edit().putString("plan:${plan.id}",plan.json()).putString("focused",plan.id).commit()) {
            "Could not save the batch queue"
        }
    }

    // The plan and request IDs are durable before enqueue. Replaying a pending submission is idempotent.
    fun ensureEnqueued(plan: BatchPlan) {
        if (prefs.getBoolean("submitted:${plan.id}",false)) return
        if (plan.continuous) {
            require(plan.items.isNotEmpty())
            val request = OneTimeWorkRequestBuilder<CompilationWorker>().setId(plan.workerId)
                .setInputData(workDataOf(KEY_BATCH_ID to plan.id, KEY_CONTINUOUS_BATCH to true)).build()
            manager.enqueueUniqueWork(plan.workName, ExistingWorkPolicy.KEEP, request).result.get()
            check(prefs.edit().putBoolean("submitted:${plan.id}",true).commit())
            return
        }
        // Previously submitted plans keep their original worker IDs.
        val requests = plan.items.map { item ->
            OneTimeWorkRequestBuilder<CompilationWorker>().setId(item.id).setInputData(workDataOf(
                KEY_BATCH_ID to plan.id,
                CompilationWorker.KEY_SOURCE_URI to item.uri,
                CompilationWorker.KEY_SCAN_WINDOW to plan.area,
                CompilationWorker.KEY_CHECKPOINT_INTERVAL_MS to (compilationScanProfiles().firstOrNull { it.scannerProfileId == plan.profile }?.frameStepMs ?: 30_000L),
                "indexedRefinement" to plan.indexedRefinement,
                "fastExport" to plan.fastExport,
                "hybridExport" to plan.hybridExport,
                CompilationWorker.KEY_SCANNER_PROFILE_ID to plan.profile,
                CompilationWorker.KEY_QUALITY_ORDINAL to plan.quality,
                CompilationWorker.KEY_FORMAT_ORDINAL to plan.format,
                CompilationWorker.KEY_TRANSITION_STYLE_ORDINAL to plan.style,
                CompilationJobContract.KEY_EXPECTED_OUTPUT_PATH to item.path
            )).build()
        }
        var chain = manager.beginUniqueWork(plan.workName, ExistingWorkPolicy.KEEP, requests.first())
        requests.drop(1).forEach { chain = chain.then(it) }
        chain.enqueue().result.get()
        check(prefs.edit().putBoolean("submitted:${plan.id}",true).commit())
    }

    fun inputFor(plan: BatchPlan, item: BatchItem): Data = workDataOf(
        KEY_BATCH_ID to plan.id,
        CompilationWorker.KEY_SOURCE_URI to item.uri,
        CompilationWorker.KEY_SCAN_WINDOW to plan.area,
        CompilationWorker.KEY_CHECKPOINT_INTERVAL_MS to (compilationScanProfiles().firstOrNull { it.scannerProfileId == plan.profile }?.frameStepMs ?: 30_000L),
                "indexedRefinement" to plan.indexedRefinement,
                "fastExport" to plan.fastExport,
                "hybridExport" to plan.hybridExport,
        CompilationWorker.KEY_SCANNER_PROFILE_ID to plan.profile,
        CompilationWorker.KEY_QUALITY_ORDINAL to plan.quality,
        CompilationWorker.KEY_FORMAT_ORDINAL to plan.format,
        CompilationWorker.KEY_TRANSITION_STYLE_ORDINAL to plan.style,
        CompilationJobContract.KEY_EXPECTED_OUTPUT_PATH to item.path
    )

    fun continuousProgress(item: BatchItem, info: WorkInfo?): ItemProgress {
        result(item.id)?.let { return display.progress(item.id, 100, it) }
        val terminal = when (info?.state) {
            WorkInfo.State.CANCELLED -> BatchResult(BatchOutcome.CANCELLED,"Batch cancelled")
            WorkInfo.State.FAILED -> BatchResult(BatchOutcome.FAILED,
                info.outputData.getString(CompilationWorker.KEY_ERROR_MESSAGE) ?: "Batch interrupted; retry this video")
            WorkInfo.State.SUCCEEDED -> BatchResult(BatchOutcome.FAILED,"Missing video result; retry this video")
            else -> null
        }
        if (terminal != null) {
            return display.progress(item.id, 100, storeResult(item.id, terminal, observer = true))
        }
        val live = info?.progress?.getString(KEY_ACTIVE_ITEMS)
        val percent = if (live != null) decodeLiveBatchItems(live).firstOrNull { it.id == item.id }?.percent ?: 0
            else if (info?.progress?.getString(KEY_ACTIVE_ITEM) == item.id.toString())
                info.progress.getInt(CompilationWorker.KEY_PROGRESS_PERCENT,0) else 0
        return display.progress(item.id, percent)
    }

    fun result(id: UUID): BatchResult? = prefs.getString("result:$id",null)?.let {
        val j = JSONObject(it)
        BatchResult(BatchOutcome.valueOf(j.getString("outcome")), j.optString("detail"), j.optBoolean("checkScanArea"))
    }

    fun finish(id: UUID, result: BatchResult) {
        storeResult(id, result, observer = false)
    }

    private fun storeResult(id: UUID, candidate: BatchResult, observer: Boolean): BatchResult = synchronized(resultLock) {
        val prior = result(id)
        val result = resolveBatchResult(prior, candidate, observer)
        if (result == prior) return@synchronized result
        val value = JSONObject().put("outcome",result.outcome.name).put("detail",result.detail)
            .put("checkScanArea", result.checkScanArea).toString()
        check(prefs.edit().putString("result:$id",value).commit()) { "Could not save the video result" }
        result
    }

    fun outcome(data: Data): BatchResult = when {
        !data.getString(CompilationWorker.KEY_OUTPUT_PATH).isNullOrEmpty() ->
            BatchResult(BatchOutcome.SAVED,data.getString(CompletionAutomation.KEY_COMPLETION_STATUS) ?: "Ready to open or save")
        data.getBoolean(CompilationWorker.KEY_NO_TRANSITIONS_DETECTED,false) ->
            BatchResult(BatchOutcome.NO_MATCHES,
                data.getString(CompilationWorker.KEY_ERROR_MESSAGE) ?: "No matching transitions",
                data.getBoolean(CompilationWorker.KEY_CHECK_SCAN_AREA, false))
        else -> BatchResult(BatchOutcome.FAILED,data.getString(CompilationWorker.KEY_ERROR_MESSAGE) ?: "Compilation failed")
    }

    fun progress(item: BatchItem, info: WorkInfo?): ItemProgress {
        val saved = result(item.id)
        if (saved != null) return display.progress(item.id, 100, saved)
        val terminal = when (info?.state) {
            WorkInfo.State.CANCELLED -> BatchResult(BatchOutcome.CANCELLED,"Cancelled")
            WorkInfo.State.FAILED, WorkInfo.State.SUCCEEDED -> outcome(info.outputData)
            else -> null
        }
        val resolved = terminal?.let { storeResult(item.id, it, observer = true) }
        return display.progress(item.id, info?.progress?.getInt(CompilationWorker.KEY_PROGRESS_PERCENT,0) ?: 0, resolved)
    }

    companion object {
        // The worker and Activity hold separate BatchQueue instances in the same process.
        private val resultLock = Any()
        const val KEY_BATCH_ID = "compilationBatchId"
        const val KEY_CONTINUOUS_BATCH = "continuousBatch"
        const val KEY_ACTIVE_ITEM = "activeBatchItem"
        const val KEY_ACTIVE_ITEMS = "activeBatchItems"
    }
}
