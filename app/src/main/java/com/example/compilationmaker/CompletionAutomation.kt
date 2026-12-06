package com.example.compilationmaker

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File

internal data class CompletionOptions(val autoSave: Boolean = false, val autoDelete: Boolean = false) {
    fun withSave(enabled: Boolean) = copy(autoSave = enabled, autoDelete = enabled && autoDelete)
    fun withDelete(enabled: Boolean) = copy(autoSave = autoSave || enabled, autoDelete = enabled)
    fun mayDelete(confirmed: Boolean, verifiedPublicCopy: Boolean) =
        autoSave && autoDelete && confirmed && verifiedPublicCopy
}

internal data class CompletionReceipt(
    val id: String, val source: String, val outputPath: String, val savedUri: String,
    val bytes: Long, val durationMs: Long, val confirmed: Boolean, val deletion: String
) {
    fun json() = JSONObject().put("id",id).put("source",source).put("output",outputPath)
        .put("saved",savedUri).put("bytes",bytes).put("duration",durationMs)
        .put("confirmed",confirmed).put("deletion",deletion).toString()
    companion object {
        fun parse(raw: String) = JSONObject(raw).let {
            CompletionReceipt(it.getString("id"),it.getString("source"),it.getString("output"),
                it.getString("saved"),it.getLong("bytes"),it.getLong("duration"),
                it.getBoolean("confirmed"),it.getString("deletion"))
        }
    }
}

/** Public export and deletion are independent of the Activity lifecycle. */
internal class CompletionAutomation(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("completion_automation",Context.MODE_PRIVATE)

    fun options() = synchronized(lock) {
        val save = prefs.getBoolean("auto_save",false)
        CompletionOptions(save,save && prefs.getBoolean("auto_delete",false))
    }

    fun setOptions(value: CompletionOptions) = synchronized(lock) {
        val edit = prefs.edit().putBoolean("auto_save",value.autoSave)
            .putBoolean("auto_delete",value.autoSave && value.autoDelete)
        // Turning deletion off revokes any outstanding app-side deletion requests.
        if (!value.autoDelete || !value.autoSave) {
            receipts().filter { it.deletion == "pending" || it.deletion == "ready" }.forEach {
                edit.putString("receipt:${it.id}",it.copy(deletion="kept").json())
            }
        }
        check(edit.commit())
    }

    fun receipt(id: String): CompletionReceipt? = synchronized(lock) {
        prefs.getString("receipt:$id",null)?.let { runCatching { CompletionReceipt.parse(it) }.getOrNull() }
    }

    fun allReceipts(): List<CompletionReceipt> = synchronized(lock) { receipts() }

    private fun receipts(): List<CompletionReceipt> = prefs.all.entries.mapNotNull { (key,value) ->
        if (!key.startsWith("receipt:") || value !is String) null
        else runCatching { CompletionReceipt.parse(value) }.getOrNull()
    }

    private fun remember(receipt: CompletionReceipt) {
        check(prefs.edit().putString("receipt:${receipt.id}",receipt.json()).commit()) {
            "Could not persist public export receipt"
        }
    }

    fun pending(): List<CompletionReceipt> = synchronized(lock) {
        if (!options().autoDelete) emptyList() else receipts().filter { it.deletion == "pending" }
    }

    fun resolvePending(ids: List<String>, deleted: Boolean) = synchronized(lock) {
        for (id in ids) {
            val row = receipt(id) ?: continue
            if (row.deletion != "pending") continue
            remember(row.copy(deletion=if (deleted) "deleted" else "kept"))
            if (deleted) runCatching { SourceHistoryStore(app).markSourceDeleted(row.source) }
        }
    }

    fun mediaItem(source: Uri): Uri? {
        if (source.scheme != "content") return null
        val candidate = if (source.authority == "media") source else if (Build.VERSION.SDK_INT >= 29)
            runCatching { MediaStore.getMediaUri(app,source) }.getOrNull() else null
        return candidate?.takeIf {
            it.authority == "media" && it.lastPathSegment?.toLongOrNull() != null && it.pathSegments.size >= 3
        }
    }

    fun validPublicCopy(row: CompletionReceipt): Boolean = runCatching {
        val uri = Uri.parse(row.savedUri)
        if (uri.authority != "media" || uri == Uri.parse(row.source) || row.bytes <= 0L || row.durationMs <= 0L) return false
        val length = resolver.openAssetFileDescriptor(uri,"r")?.use { it.length } ?: return false
        if (length != row.bytes) return false
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(app,uri)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val video = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            video == "yes" && kotlin.math.abs(duration-row.durationMs) <= 1000L
        } finally { retriever.release() }
    }.getOrDefault(false)

    suspend fun finish(id: String, source: Uri, output: VerifiedCompilationOutput,
                       format: ExportFormat, confirmed: Boolean, history: SourceHistoryStore): String {
        val initial = options()
        if (!initial.autoSave) return "Original kept · manual saving"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "Auto save unavailable · original kept"
        val old = receipt(id)
        if (old != null && old.source == source.toString() && old.outputPath == output.file.absolutePath &&
            validPublicCopy(old)) return describe(old)
        var created: Uri? = null
        var durable = false
        try {
            val safeFormat = if (format == ExportFormat.Webm) ExportFormat.Mp4 else format
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME,"compilation_$id.${safeFormat.extension}")
                put(MediaStore.Video.Media.MIME_TYPE,safeFormat.mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH,"${Environment.DIRECTORY_MOVIES}/CompilationMaker")
                put(MediaStore.Video.Media.IS_PENDING,1)
            }
            val destination = requireNotNull(resolver.insert(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values))
            created = destination
            check(destination != source)
            val buffer = ByteArray(1024*1024)
            var written = 0L
            resolver.openOutputStream(destination,"w").use { stream ->
                val sink = requireNotNull(stream)
                output.file.inputStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        sink.write(buffer,0,count)
                        written += count
                    }
                }
                sink.flush()
            }
            check(written == output.sizeBytes && written > 0)
            val row = CompletionReceipt(id,source.toString(),output.file.absolutePath,
                destination.toString(),written,output.durationMs,confirmed,"kept")
            check(validPublicCopy(row)) { "Saved copy could not be verified" }
            val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING,0) }
            check(resolver.update(destination,publish,null,null) == 1) { "Could not publish saved video" }
            check(validPublicCopy(row)) { "Published copy could not be verified" }
            // Persist the verified public copy before ever touching the original.
            val final = synchronized(lock) {
                val eligible = options().mayDelete(confirmed,true)
                val ready = row.copy(deletion=if (eligible) "ready" else "kept")
                remember(ready)
                durable = true
                val result = if (eligible) deleteOrQueue(ready,source,history) else ready
                remember(result)
                result
            }
            return describe(final)
        } catch (cancelled: CancellationException) {
            if (!durable) created?.let { runCatching { resolver.delete(it,null,null) } }
            throw cancelled
        } catch (failure: Exception) {
            if (!durable) created?.let { runCatching { resolver.delete(it,null,null) } }
            AppLog.w(app,"CompletionAutomation","Auto completion action failed; preserving original unless already authorized",failure)
            return if (durable) "Saved to Movies · check original status" else "Auto save failed · original kept"
        }
    }

    private fun deleteOrQueue(row: CompletionReceipt, source: Uri, history: SourceHistoryStore): CompletionReceipt {
        if (!options().mayDelete(row.confirmed,validPublicCopy(row))) return row.copy(deletion="kept")
        val granted = app.checkUriPermission(source,android.os.Process.myPid(),android.os.Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val media = mediaItem(source)
        if (media?.toString() == row.savedUri) return row.copy(deletion="kept")
        val deleted = runCatching {
            when {
                granted && DocumentsContract.isDocumentUri(app,source) -> DocumentsContract.deleteDocument(resolver,source)
                granted || source.authority == "media" -> resolver.delete(source,null,null) > 0
                else -> false
            }
        }.getOrDefault(false)
        if (deleted) {
            runCatching { history.markSourceDeleted(row.source) }
            return row.copy(deletion="deleted")
        }
        // Never infer the original by filename. Only request consent for its exact mapped URI.
        return row.copy(deletion=if (Build.VERSION.SDK_INT >= 30 && media != null) "pending" else "kept")
    }

    fun describe(row: CompletionReceipt): String = when (row.deletion) {
        "deleted" -> "Saved to Movies · original deleted"
        "pending" -> "Saved to Movies · deletion approval needed"
        "ready" -> "Saved to Movies · original status unconfirmed"
        else -> "Saved to Movies · original kept"
    }

    companion object {
        private val lock = Any()
        const val KEY_COMPLETION_STATUS = "completionAutomationStatus"
    }
}
