package com.example.compilationmaker

import android.content.Context
import android.net.Uri
import com.hughbechainez.numberchangedetector.scanner.DigitRecognitionStatus
import com.hughbechainez.numberchangedetector.scanner.generateCheckpointTimestamps
import com.hughbechainez.numberchangedetector.scanner.ScanMetrics
import com.hughbechainez.numberchangedetector.scanner.ScanProfile as DetectorProfile
import com.hughbechainez.numberchangedetector.scanner.ScanWindow as DetectorWindow
import com.hughbechainez.numberchangedetector.scanner.TransitionDetectionResult
import com.hughbechainez.numberchangedetector.scanner.TransitionMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * In-process confirmed marks only. No videos, bitmaps, raw OCR strings, reports, open URIs
 * or clip files are retained. The worker publishes a ticket only after a verified success.
 * A missed or expired ticket always takes the normal path.
 */
internal class VerifiedScanReuse(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    data class Policy(
        val roi: ScanWindow, val durationMs: Long, val rotation: Int, val version: Int,
        val intervalMs: Long = 30_000L, val profile: String = "FAST_REUSE",
        val indexed: Boolean = true, val preprocessing: String = "upright-320-640-v1"
    )

    internal data class Key(val uri: String, val stamp: VerifiedExportReuse.Stamp, val policy: Policy)
    internal data class Entry(
        val hash: ByteArray, val at: Long, val scannerVersion: String,
        val marks: List<TransitionMark>, val scanMs: Long
    )
    private val entries = LinkedHashMap<Key, Entry>(8, 0.75f, true)

    private fun expired(entry: Entry) = now() - entry.at !in 0L until TTL_MS

    @Synchronized private fun get(key: Key): Entry? {
        entries.entries.removeAll { expired(it.value) }
        return entries[key]
    }

    @Synchronized private fun put(key: Key, entry: Entry) {
        entries[key] = entry
        while (entries.size > 8) entries.remove(entries.keys.first())
    }

    @Synchronized private fun invalidate(uri: String) {
        entries.keys.removeAll { it.uri == uri }
    }

    inner class Ticket internal constructor(
        private val source: VerifiedExportReuse.Source,
        private val key: Key,
        private val hash: ByteArray,
        val lookupMs: Long
    ) {
        private var pending: Entry? = null
        private var validated: Entry? = null
        var used = false
            private set
        var recorded = false
            private set
        var commitMs = 0L
            private set

        suspend fun read(): TransitionDetectionResult? = optional(source.uri) {
            val saved = get(key) ?: return@optional null
            if (!hash.contentEquals(saved.hash) || source.stamp() != key.stamp) {
                invalidate(source.uri)
                return@optional null
            }
            if (lookupMs >= saved.scanMs / 4) return@optional null
            val policy = key.policy
            val roi = policy.roi
            currentCoroutineContext().ensureActive()
            used = true
            TransitionDetectionResult(
                sourceUri = key.uri, videoDurationMs = policy.durationMs,
                roi = DetectorWindow(roi.xPercent, roi.yPercent, roi.widthPercent, roi.heightPercent).normalized(),
                profile = DetectorProfile.FAST_REUSE, transitions = saved.marks.toList(), checkpoints = emptyList(),
                metrics = ScanMetrics(
                    scannerVersion = saved.scannerVersion, wallClockMs = lookupMs, checkpointCount = 0,
                    decodedFrameCount = 0, ocrInferenceCount = 0, candidateCount = saved.marks.size,
                    confirmedTransitionCount = saved.marks.size, videoToWallSpeed = 0f,
                    diagnosticMetrics = mapOf("verifiedScanReuse" to 1L, "originalScanMs" to saved.scanMs)
                ),
                warnings = emptyList()
            )
        }

        fun stage(result: TransitionDetectionResult) {
            validated = null
            pending = null
            val p = key.policy
            val marks = result.transitions
            val m = result.metrics
            if (used || result.profile != DetectorProfile.FAST_REUSE || result.sourceUri != key.uri ||
                result.videoDurationMs != p.durationMs || result.warnings.isNotEmpty() ||
                result.roi != p.roi.run { DetectorWindow(xPercent, yPercent, widthPercent, heightPercent).normalized() } ||
                m.candidateCount != marks.size || m.confirmedTransitionCount != marks.size ||
                marks.size !in 1..512 || m.checkpointCount < 2 || m.wallClockMs < 500 ||
                result.checkpoints.size != m.checkpointCount ||
                result.checkpoints.map { it.timeMs } != generateCheckpointTimestamps(p.durationMs, p.intervalMs) ||
                result.checkpoints.any { point ->
                    val evidence = point.evidence
                    evidence == null || evidence.parsedNumber != point.value ||
                        when (evidence.status) {
                            DigitRecognitionStatus.PARSED -> point.value == null
                            DigitRecognitionStatus.NO_TEXT -> point.value != null
                            else -> true
                        }
                } ||
                (m.diagnosticMetrics["missingFrames"] ?: 0) > 0 ||
                (m.diagnosticMetrics["ambiguousSixNineMarks"] ?: 0) > 0 ||
                lookupMs * 20 > m.wallClockMs || m.scannerVersion.isBlank() ||
                marks.zipWithNext().any { (a, b) -> a.actualFramePtsMs >= b.actualFramePtsMs } ||
                marks.any { it.confirmation != "CONFIRMED_TRANSITION" || it.confidence !in 0.75f..1f ||
                    it.actualFramePtsMs !in 0L until p.durationMs || it.actualFramePtsMs != it.eventBoundaryMs }
            ) return
            pending = Entry(hash, now(), m.scannerVersion, marks.map { it.copy(evidence = emptyList()) }, m.wallClockMs)
        }

        // Do the expensive, cancellable content check before publishing any success state.
        suspend fun validate() {
            val saved = pending ?: return
            pending = null
            val start = now()
            optional(source.uri) {
                if (expired(saved) || source.stamp() != key.stamp ||
                    !hash.contentEquals(fingerprint(source, key.stamp)) || source.stamp() != key.stamp
                ) {
                    invalidate(source.uri)
                    return@optional
                }
                currentCoroutineContext().ensureActive()
                if ((lookupMs + now() - start) * 10 <= saved.scanMs) {
                    validated = saved
                }
            }
            commitMs = now() - start
        }

        // Publication only follows a successful job. Check for edits during public saving.
        suspend fun commit() {
            if (pending != null) validate()
            val saved = validated ?: return
            validated = null
            optional(source.uri) {
                if (expired(saved) || source.stamp() != key.stamp) {
                    invalidate(source.uri)
                    return@optional
                }
                currentCoroutineContext().ensureActive()
                put(key, saved)
                recorded = true
            }
        }
    }

    // A new source or an edit must not inherit old marks, even for same-size, in-place writes.
    suspend fun prepare(source: VerifiedExportReuse.Source, policy: Policy): Ticket? = optional(source.uri) {
        val start = now()
        if (policy.profile != "FAST_REUSE" || policy.intervalMs != 30_000L || !policy.indexed ||
            policy.rotation !in setOf(0, 90, 180, 270) || policy.durationMs !in 90_000L..86_400_000L) return@optional null
        val stamp = source.stamp()
        if (stamp == null || stamp.generation <= 0L || stamp.bytes !in 1L..MAX_BYTES || stamp.version.isBlank()) {
            invalidate(source.uri)
            return@optional null
        }
        val key = Key(source.uri, stamp, policy)
        val hash = fingerprint(source, stamp)
        check(source.stamp() == stamp)
        Ticket(source, key, hash, (now() - start).coerceAtLeast(0L))
    }

    private suspend fun fingerprint(source: VerifiedExportReuse.Source, stamp: VerifiedExportReuse.Stamp) =
        requireNotNull(source.open()).use { VerifiedExportReuse.digest(it, stamp.bytes) }

    private suspend inline fun <T> optional(uri: String, block: () -> T): T? {
        currentCoroutineContext().ensureActive()
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalidate(uri)
            currentCoroutineContext().ensureActive()
            null
        }
    }

    companion object {
        const val TTL_MS = 30 * 60 * 1_000L
        const val MAX_BYTES = 384L * 1024 * 1024
        private val shared = VerifiedScanReuse()

        suspend fun forMedia(context: Context, uri: Uri, policy: Policy): Ticket? {
            val source = VerifiedExportReuse.localSource(context, uri) ?: return null
            return shared.prepare(source, policy)
        }
    }
}
