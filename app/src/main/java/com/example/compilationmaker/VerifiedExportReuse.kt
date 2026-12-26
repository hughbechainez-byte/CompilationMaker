package com.example.compilationmaker

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * One in-process entry points at a prior job's private file. No media is retained on its behalf.
 * Call on Dispatchers.IO. A copied result must still pass the caller's normal final verification.
 */
@SuppressLint("NewApi") // Production construction is gated on MediaStore generation support (API 30).
internal class VerifiedExportReuse private constructor(
    private val key: Key,
    private val source: Source,
    private val sourceHash: ByteArray
) {
    internal data class Stamp(val volume: String, val version: String, val generation: Long, val bytes: Long, val rowId: Long)
    internal class Source(val uri: String, val stamp: () -> Stamp?, val open: () -> InputStream?)
    private data class Key(val dir: File, val uri: String, val stamp: Stamp, val settings: String, val version: Int)
    private class Entry(val key: Key, val sourceHash: ByteArray, val file: File, val bytes: Long, val hash: ByteArray)
    private var pendingCopy: Pair<File, Entry>? = null

    suspend fun tryCopy(output: File): Boolean = optional {
        val prior = last.get() ?: return@optional false
        if (prior.key != key || !prior.sourceHash.contentEquals(sourceHash)) return@optional false
        if (!isPrivate(output) || output == prior.file || output.exists() ||
            !isPrivate(prior.file) || prior.file.length() != prior.bytes || source.stamp() != key.stamp
        ) return@optional false

        // CREATE_NEW rejects existing files, including dangling links. Only clean up our own partial file.
        var created = false
        var accepted = false
        try {
            val copiedHash = Files.newInputStream(prior.file.toPath(), NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(output.toPath(), CREATE_NEW, WRITE).use { sink ->
                    created = true
                    digest(input, prior.bytes, sink)
                }
            }
            if (!copiedHash.contentEquals(prior.hash) || output.length() != prior.bytes ||
                !sourceMatches() || last.get() !== prior
            ) return@optional false
            currentCoroutineContext().ensureActive()
            pendingCopy = output to prior
            accepted = true
            true
        } finally {
            if (created && !accepted) output.delete()
        }
    } ?: false

    suspend fun record(verified: VerifiedCompilationOutput): Boolean = optional {
        val pending = pendingCopy
        pendingCopy = null
        val file = verified.file
        if (verified.uri.isBlank() || verified.durationMs <= 0 || !isPrivate(file) ||
            verified.sizeBytes !in 1..MAX_BYTES || file.length() != verified.sizeBytes
        ) return@optional false
        val hash = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { digest(it, verified.sizeBytes) }
        // Check the new file itself after verification, not just the bytes sent to its stream.
        if (pending != null && (file != pending.first || !hash.contentEquals(pending.second.hash))) return@optional false
        if (!sourceMatches() || file.length() != verified.sizeBytes) return@optional false
        currentCoroutineContext().ensureActive()
        val entry = Entry(key, sourceHash, file, verified.sizeBytes, hash)
        if (pending != null) return@optional last.compareAndSet(pending.second, entry)
        last.set(entry)
        true
    } ?: false

    private fun isPrivate(file: File): Boolean =
        file.parentFile == key.dir && file.extension.equals("mp4", ignoreCase = true) &&
            !Files.isSymbolicLink(key.dir.toPath()) && !Files.isSymbolicLink(file.toPath()) &&
            (!file.exists() || file.isFile)

    // Hash again across the render/copy boundary, including same-size in-place edits with stale metadata.
    private suspend fun sourceMatches(): Boolean =
        source.stamp() == key.stamp && source.open()?.use { digest(it, key.stamp.bytes) }?.contentEquals(sourceHash) == true &&
            source.stamp() == key.stamp

    companion object {
        private const val MAX_BYTES = 128L * 1024 * 1024
        private val last = AtomicReference<Entry?>()

        suspend fun prepare(context: Context, sourceUri: Uri, settingsAndWindowsKey: String): VerifiedExportReuse? {
            val source = localSource(context, sourceUri) ?: return null
            return prepare(File(context.filesDir, "compilations"), source, settingsAndWindowsKey, BuildConfig.VERSION_CODE)
        }

        internal suspend fun localSource(context: Context, sourceUri: Uri): Source? = optional {
            if (Build.VERSION.SDK_INT < 30 || sourceUri.scheme != "content" ||
                sourceUri.query != null || sourceUri.fragment != null
            ) return@optional null
            // Document grants need not confer access to the matching MediaStore row. If they
            // don't, skip reuse. Only the original URI is ever opened for content or keyed.
            val media = when (sourceUri.authority) {
                MediaStore.AUTHORITY -> sourceUri
                "com.android.providers.media.documents", "com.android.externalstorage.documents" -> {
                    if (!DocumentsContract.isDocumentUri(context, sourceUri)) return@optional null
                    MediaStore.getMediaUri(context, sourceUri) ?: return@optional null
                }
                else -> return@optional null
            }
            if (media.scheme != "content" || media.authority != MediaStore.AUTHORITY) return@optional null
            val path = media.pathSegments
            val video = path.size == 4 && path[1] == "video" && path[2] == "media"
            val mappedFile = media != sourceUri && path.size == 3 && path[1] == "file"
            if (!video && !mappedFile) return@optional null
            val id = path.last().toLongOrNull()?.takeIf { it > 0 } ?: return@optional null
            val resolver = context.contentResolver
            val columns = arrayOf(MediaColumns._ID, MediaColumns.VOLUME_NAME, MediaColumns.GENERATION_MODIFIED,
                MediaColumns.SIZE, MediaColumns.IS_PENDING, MediaColumns.IS_TRASHED, MediaColumns.MIME_TYPE)
            Source(sourceUri.toString(), stamp = {
                resolver.query(media, columns, null, null, null)?.use { row ->
                    if (row.count != 1 || !row.moveToFirst() || columns.indices.any { row.isNull(it) } ||
                        row.getLong(0) != id || row.getInt(4) != 0 || row.getInt(5) != 0 ||
                        !row.getString(6).startsWith("video/")
                    ) return@use null
                    val volume = row.getString(1)
                    if (volume != MediaStore.VOLUME_EXTERNAL_PRIMARY ||
                        (path[0] != volume && path[0] != MediaStore.VOLUME_EXTERNAL)
                    ) return@use null
                    Stamp(volume, MediaStore.getVersion(context, volume), row.getLong(2), row.getLong(3), id)
                }
            }, open = { resolver.openInputStream(sourceUri) })
        }

        internal suspend fun prepare(dir: File, source: Source, settings: String, version: Int): VerifiedExportReuse? = optional {
            if (settings.isBlank() || settings.length > 16_384 || !dir.isDirectory || Files.isSymbolicLink(dir.toPath()))
                return@optional null
            val stamp = source.stamp() ?: return@optional null
            if (stamp.generation <= 0 || stamp.bytes !in 1..MAX_BYTES || stamp.version.isBlank()) return@optional null
            val hash = source.open()?.use { digest(it, stamp.bytes) } ?: return@optional null
            if (source.stamp() != stamp) return@optional null
            VerifiedExportReuse(Key(dir, source.uri, stamp, settings, version), source, hash)
        }

        internal suspend fun digest(input: InputStream, expected: Long, copy: OutputStream? = null): ByteArray {
            val started = System.nanoTime()
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(256 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                check(System.nanoTime() - started <= 2_000_000_000L)
                if (n < 0) break
                check(n > 0 && total + n <= expected)
                md.update(buffer, 0, n)
                copy?.write(buffer, 0, n)
                total += n
            }
            check(total == expected)
            return md.digest()
        }

        private suspend inline fun <T> optional(block: () -> T): T? {
            currentCoroutineContext().ensureActive()
            return try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        }
    }
}
