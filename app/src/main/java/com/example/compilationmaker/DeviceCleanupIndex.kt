package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaMetadataRetriever
import androidx.work.WorkManager
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal data class CleanupMedia(val uri: Uri,val name: String,val path: String,val bytes: Long)
internal data class CleanupPair(val original: CleanupMedia,val export: CleanupMedia)
internal data class HeldVideo(val file: File,val publicCopy: CleanupMedia?)
internal data class DeviceCleanupSnapshot(
    val downloads: List<CleanupMedia>, val exports: List<CleanupMedia>,
    val pairs: List<CleanupPair>, val held: List<HeldVideo>
)
internal fun isCleanupFolder(path: String, root: String): Boolean =
    path.trim('/').let { it.equals(root,true) || it.startsWith("$root/",true) }

/** Only exact recorded source links plus a verified public copy qualify for bulk deletion. */
internal class DeviceCleanupIndex(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences("public_export_index",Context.MODE_PRIVATE)
    private val automation = CompletionAutomation(app)
    private val history = SourceHistoryStore(app)

    fun idle(): Boolean = runCatching {
        WorkManager.getInstance(app).getWorkInfosByTag(CompilationWorker::class.java.name).get()
            .none { !it.state.isFinished }
    }.getOrDefault(false)

    private fun videos(): List<CleanupMedia> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return resolver.query(collection,arrayOf(MediaStore.Video.Media._ID,MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.RELATIVE_PATH,MediaStore.Video.Media.SIZE),
            "${MediaStore.Video.Media.IS_PENDING}=0",null,null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(CleanupMedia(Uri.withAppendedPath(collection,c.getLong(0).toString()),
                        c.getString(1).orEmpty(),c.getString(2).orEmpty(),c.getLong(3)))
                }
            }
        }.orEmpty()
    }

    private fun heldFiles(): List<File> {
        val roots = listOfNotNull(File(app.filesDir,"compilations"),
            app.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { File(it,"CompilationMaker") })
        return roots.flatMap { root ->
            root.listFiles().orEmpty().filter { file ->
                file.isFile && file.extension.lowercase() in setOf("mp4","mov","webm","mkv") &&
                    file.canonicalFile.parentFile == root.canonicalFile
            }
        }.distinctBy { it.absolutePath }
    }

    private fun hash(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024*1024)
        input.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                md.update(buffer,0,n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun fileHash(file: File): String? = runCatching { hash(file.inputStream()) }.getOrNull()
    private fun mediaHash(uri: Uri): String? = runCatching { resolver.openInputStream(uri)?.let(::hash) }.getOrNull()
    private fun readableVideo(uri: Uri): Boolean = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(app,uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes" &&
                (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) > 0
        } finally { retriever.release() }
    }.getOrDefault(false)

    private fun mappedSource(raw: String): Uri? = automation.mediaItem(Uri.parse(raw))
    private fun sameMedia(a: Uri,b: Uri): Boolean {
        if (a == b) return true
        // The legacy external alias may refer to the primary volume. Require an actual
        // query of its volume, never compare IDs alone across storage volumes.
        fun key(uri: Uri): Pair<String,Long>? = runCatching {
            resolver.query(uri,arrayOf(MediaStore.MediaColumns.VOLUME_NAME,MediaStore.MediaColumns._ID),
                null,null,null)?.use { c -> if(c.moveToFirst()) c.getString(0) to c.getLong(1) else null }
        }.getOrNull()
        val k = key(a) ?: return false
        return k == key(b)
    }

    /** Persist the byte-exact public copy so source associations survive private cleanup. */
    fun rememberCopy(file: File, publicUri: Uri) {
        if (Build.VERSION.SDK_INT < 29 || !file.isFile) return
        val fingerprint = fileHash(file) ?: return
        val exported = videos().firstOrNull {
            isCleanupFolder(it.path,"Movies/CompilationMaker") && sameMedia(it.uri,publicUri)
        } ?: return
        if (exported.bytes != file.length() || mediaHash(exported.uri) != fingerprint || !readableVideo(exported.uri)) return
        check(prefs.edit().putString("copy:${file.absolutePath}",JSONObject()
            .put("uri",exported.uri.toString()).put("hash",fingerprint).put("bytes",exported.bytes).toString()).commit())
    }

    fun scan(): DeviceCleanupSnapshot {
        val all = videos()
        val exports = all.filter { isCleanupFolder(it.path,"Movies/CompilationMaker") && it.bytes > 0 }
        val downloads = all.filter { isCleanupFolder(it.path,"Download") || isCleanupFolder(it.path,"Downloads") }
        val hashes = mutableMapOf<Uri,String?>()
        fun digest(video: CleanupMedia): String? {
            if (!hashes.containsKey(video.uri)) hashes[video.uri] = mediaHash(video.uri)
            return hashes[video.uri]
        }
        val paths = heldFiles()
        val copies = mutableMapOf<String,CleanupMedia>()
        // Exact persisted copy records work even after app-only copies have been removed.
        prefs.all.forEach { (key,value) ->
            if (!key.startsWith("copy:") || value !is String) return@forEach
            runCatching {
                val row = JSONObject(value)
                val match = exports.firstOrNull { it.uri.toString() == row.getString("uri") && it.bytes == row.getLong("bytes") }
                if (match != null && digest(match) == row.getString("hash") && readableVideo(match.uri))
                    copies[key.removePrefix("copy:")] = match
            }
        }
        // Auto-save receipts link to an actual public MediaStore row.
        val receipts = automation.allReceipts()
        for (receipt in receipts) {
            val match = exports.firstOrNull { sameMedia(it.uri,Uri.parse(receipt.savedUri)) } ?: continue
            if (automation.validPublicCopy(receipt)) copies[receipt.outputPath] = match
        }
        // Recover legacy manual saves, which used unrelated timestamp names.
        for (file in paths) {
            val possible = exports.filter { it.bytes == file.length() }
            if (possible.isEmpty()) continue
            val fingerprint = fileHash(file) ?: continue
            val match = possible.firstOrNull { digest(it) == fingerprint && readableVideo(it.uri) } ?: continue
            copies[file.absolutePath] = match
            prefs.edit().putString("copy:${file.absolutePath}",JSONObject().put("uri",match.uri.toString())
                .put("hash",fingerprint).put("bytes",match.bytes).toString()).commit()
        }
        val recordedHistory = history.load()
        val links = recordedHistory.filter { !it.sourceDeleted && it.confirmed != false }.map { it.sourceUri to it.outputPath }.toMutableList()
        // Older batch results also record exact source/output paths. Never infer from dates or names.
        val queue = BatchQueue(app)
        queue.history().forEach { plan -> plan.items.forEach { item ->
            if (!plan.fastExport && !plan.hybridExport && plan.profile !in setOf("FAST_TURBO_45","HYPER_15","HYPER_10") && queue.result(item.id)?.outcome == BatchOutcome.SAVED &&
                recordedHistory.none { it.outputPath == item.path && it.confirmed == false }) links += item.uri to item.path
        } }
        val last = CompilationJobStore(app).loadLastSuccess()
        if (last != null && last.state == CompilationPipelineState.SUCCEEDED &&
            last.settings.checkpointIntervalMs !in setOf(45_000L,15_000L,10_000L) &&
            recordedHistory.none { it.outputPath == last.outputPath && it.confirmed == false }) links += last.sourceUri to last.outputPath
        receipts.filter { it.confirmed && it.deletion != "deleted" }.forEach { links += it.source to it.outputPath }
        val excluded = (receipts.filter { !it.confirmed }.map { it.outputPath } +
            recordedHistory.filter { it.confirmed == false }.map { it.outputPath }).toSet()
        val pairs = links.distinct().mapNotNull { (source,path) ->
            if (source.isBlank() || path in excluded) return@mapNotNull null
            val export = copies[path] ?: return@mapNotNull null
            val originalUri = mappedSource(source) ?: return@mapNotNull null
            val original = downloads.firstOrNull { sameMedia(it.uri,originalUri) } ?: return@mapNotNull null
            if (sameMedia(original.uri,export.uri) || !readableVideo(export.uri)) return@mapNotNull null
            CleanupPair(original,export)
        }.distinctBy { it.original.uri }
        // Internal duplicates require exact byte equality, even if a receipt exists.
        val held = paths.map { file ->
            val candidate = copies[file.absolutePath]
            val exact = candidate?.takeIf { it.bytes == file.length() && digest(it) != null && digest(it) == fileHash(file) }
            HeldVideo(file,exact)
        }
        return DeviceCleanupSnapshot(downloads,exports,pairs,held)
    }

    fun clearHeld(includeUnsaved: Boolean): Pair<Int,Long> {
        check(idle()) { "Finish all compilations before clearing app storage" }
        val snapshot = scan()
        check(idle()) { "A compilation started; cleanup cancelled" }
        var removed = 0
        var bytes = 0L
        for (row in snapshot.held) {
            if (!includeUnsaved && row.publicCopy == null) continue
            if (!idle()) break
            val size = row.file.length()
            if (row.file.delete()) { removed++; bytes += size }
        }
        return removed to bytes
    }
}
