package com.example.compilationmaker

import com.hughbechainez.numberchangedetector.scanner.generateCheckpointTimestamps
import com.hughbechainez.numberchangedetector.scanner.DigitEvidence
import com.hughbechainez.numberchangedetector.scanner.DigitRecognitionStatus
import com.hughbechainez.numberchangedetector.scanner.StatePoint
import com.hughbechainez.numberchangedetector.scanner.ScanMetrics
import com.hughbechainez.numberchangedetector.scanner.ScanProfile as Profile
import com.hughbechainez.numberchangedetector.scanner.ScanWindow as Window
import com.hughbechainez.numberchangedetector.scanner.TransitionDetectionResult
import com.hughbechainez.numberchangedetector.scanner.TransitionMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VerifiedScanReuseTest {
    private var now = 0L
    private val cache = VerifiedScanReuse { now }
    private var bytes = byteArrayOf(1, 2, 3)
    private var stamp = VerifiedExportReuse.Stamp("external_primary", "db", 1L, 3L, 1L)
    private var permitted = true
    private val source = VerifiedExportReuse.Source("content://media/1", { stamp }, {
        if (!permitted) throw SecurityException()
        bytes.inputStream()
    })
    private val policy = VerifiedScanReuse.Policy(ScanWindow(0f, .8f, .1f, .2f), 130_000L, 0, 100)
    private val marks = listOf(TransitionMark(30_000L, 30_000L, null, 1, .94f, evidence = emptyList()),
        TransitionMark(75_000L, 75_000L, 1, 2, .98f, evidence = emptyList()))
    private val checkpoints = generateCheckpointTimestamps(policy.durationMs, policy.intervalMs).map { at ->
        val number = when {
            at < 30_000 -> null
            at < 75_000 -> 1
            else -> 2
        }
        val status = if (number == null) DigitRecognitionStatus.NO_TEXT else DigitRecognitionStatus.PARSED
        StatePoint(at, number, DigitEvidence(at, at, number, number?.toString().orEmpty(), .96f, "raw", status, 45))
    }
    private val scan = TransitionDetectionResult(
        sourceUri = source.uri, videoDurationMs = policy.durationMs,
        roi = Window(0f, .8f, .1f, .2f).normalized(), profile = Profile.FAST_REUSE,
        transitions = marks, checkpoints = checkpoints, warnings = emptyList(),
        metrics = ScanMetrics("test", 10_000, checkpoints.size, 15, 10, 2, 2, 13f)
    )
    private suspend fun ticket(p: VerifiedScanReuse.Policy = policy) = checkNotNull(cache.prepare(source, p))
    private suspend fun record() {
        val t = ticket()
        t.stage(scan)
        t.commit()
        assertTrue(t.recorded)
    }

    @Test fun onlyCommittedMarksAreReusedAndNoOcrIsClaimed(): Unit = runBlocking {
        val t = ticket()
        t.stage(scan)
        assertNull(ticket().read())
        t.commit()
        val retry = ticket()
        val hit = checkNotNull(retry.read())
        assertTrue(retry.used)
        assertEquals(marks, hit.transitions)
        assertEquals(0, hit.metrics.ocrInferenceCount)
        assertEquals(0, hit.metrics.decodedFrameCount)
        assertTrue(hit.checkpoints.isEmpty())
        assertNull(ticket(policy.copy(rotation = 90)).read())
        assertNull(ticket(policy.copy(version = 101)).read())
        assertNull(ticket(policy.copy(durationMs = 131_000)).read())
        assertNull(ticket(policy.copy(preprocessing = "other")).read())
        assertNull(ticket(policy.copy(roi = policy.roi.copy(xPercent = .1f))).read())
        assertNull(cache.prepare(source, policy.copy(profile = "FAST")))
        assertNull(cache.prepare(source, policy.copy(intervalMs = 45_000)))
        assertNull(cache.prepare(source, policy.copy(indexed = false)))
        now += VerifiedScanReuse.TTL_MS
        assertNull(ticket().read())
    }

    @Test fun editsDuringOrAfterScanAndPermissionLossInvalidate(): Unit = runBlocking {
        val t = ticket()
        t.stage(scan)
        bytes[0]++
        t.commit()
        assertFalse(t.recorded)
        record()
        bytes[0]++
        assertNull(ticket().read())
        bytes[0]--
        assertNull(ticket().read())
        record()
        stamp = stamp.copy(generation = 2)
        assertNull(ticket().read())
        record()
        permitted = false
        assertNull(cache.prepare(source, policy))
        permitted = true
        assertNull(ticket().read())
        stamp = stamp.copy(bytes = VerifiedScanReuse.MAX_BYTES + 1)
        assertNull(cache.prepare(source, policy))
    }

    @Test fun weakOrIncompleteResultsAreNeverRemembered(): Unit = runBlocking {
        for (invalid in listOf(scan.copy(warnings = listOf("fallback")), scan.copy(transitions = emptyList()),
            scan.copy(metrics = scan.metrics.copy(candidateCount = 3)), scan.copy(transitions = marks.reversed()),
            scan.copy(transitions = marks.map { it.copy(confidence = .5f) }),
            scan.copy(transitions = marks.map { it.copy(actualFramePtsMs = it.eventBoundaryMs + 2) }),
            scan.copy(metrics = scan.metrics.copy(wallClockMs = 10)))) {
            val t = ticket()
            t.stage(invalid)
            t.commit()
            assertFalse(t.recorded)
        }
        assertNull(ticket().read())
    }

    @Test fun missingFailedOrAmbiguousCheckpointsCannotQualify(): Unit = runBlocking {
        val bad = listOf(DigitRecognitionStatus.TIMEOUT, DigitRecognitionStatus.OCR_FAILURE,
            DigitRecognitionStatus.INVALID_FRAME, DigitRecognitionStatus.NO_VALID_INTEGER)
        val invalid = bad.map { status ->
            val point = checkpoints.first()
            scan.copy(checkpoints = listOf(point.copy(evidence = point.evidence!!.copy(status = status))) + checkpoints.drop(1))
        } + listOf(scan.copy(checkpoints = checkpoints.dropLast(1)),
            scan.copy(checkpoints = checkpoints.dropLast(1), metrics = scan.metrics.copy(checkpointCount = checkpoints.size - 1)),
            scan.copy(checkpoints = checkpoints.map { it.copy(evidence = null) }),
            scan.copy(metrics = scan.metrics.copy(diagnosticMetrics = mapOf("missingFrames" to 1L))),
            scan.copy(metrics = scan.metrics.copy(diagnosticMetrics = mapOf("ambiguousSixNineMarks" to 1L))))
        for (result in invalid) {
            val t = ticket()
            t.stage(result)
            t.commit()
            assertFalse(t.recorded)
        }
        assertNull(ticket().read())
    }

    @Test fun boundedCacheEvictsOldestPolicy(): Unit = runBlocking {
        for (v in 100..108) {
            val t = ticket(policy.copy(version = v))
            t.stage(scan)
            t.commit()
        }
        assertNull(ticket().read())
        assertNotNull(ticket(policy.copy(version = 108)).read())
    }

    @Test(expected = CancellationException::class)
    fun cancellationReachesWorker(): Unit = runBlocking {
        cache.prepare(VerifiedExportReuse.Source(source.uri, { stamp }, { throw CancellationException() }), policy)
        Unit
    }

    @Test fun leanSelectorRetainsLegacyChoices() {
        assertEquals(listOf("FAST_REUSE", "FAST"), visibleScanProfiles(null, false).map { it.scannerProfileId })
        assertTrue(visibleScanProfiles("FAST_TURBO_45", false).any { it.scannerProfileId == "FAST_TURBO_45" })
        assertEquals(5, visibleScanProfiles(null, true).size)
    }
}
