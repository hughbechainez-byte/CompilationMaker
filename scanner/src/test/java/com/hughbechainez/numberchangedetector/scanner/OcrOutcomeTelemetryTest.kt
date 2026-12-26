package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class OcrOutcomeTelemetryTest {
    @Test fun outcomesDistinguishRequestsFromInferencesAndRethrow() = runBlocking {
        var backend = 9
        var total = 0
        var ms = 0L
        val counts = mutableMapOf<String, Long>()
        suspend fun tracked(block: suspend () -> DigitRecognition) = trackOcrRequest(
            { backend }, { total += it }, { ms }, { key, delta ->
                counts[key] = (counts[key] ?: 0) + delta
            }, block
        )
        val result = tracked {
            backend += 2
            ms += 5
            DigitRecognition(null, "", 0f, "raw", DigitRecognitionStatus.NO_TEXT, 5L)
        }
        val cancelled = CancellationException("test")
        val failed = IllegalStateException("test")
        assertSame(cancelled, runCatching {
            tracked { backend++; ms += 3; throw cancelled }
        }.exceptionOrNull())
        assertSame(failed, runCatching {
            tracked { ms += 1; throw failed }
        }.exceptionOrNull())
        assertEquals(DigitRecognitionStatus.NO_TEXT, result.status)
        assertEquals(3, total)
        assertEquals(3L, counts.getValue("ocrRequestsStarted"))
        assertEquals(1L, counts.getValue("ocrRequestsCompleted"))
        assertEquals(1L, counts.getValue("ocrRequestsCancelled"))
        assertEquals(1L, counts.getValue("ocrRequestsFailed"))
        assertEquals(1L, counts.getValue("ocrStatus_NO_TEXT"))
        assertEquals(9L, counts.getValue("ocrWorkMs"))
        assertEquals(1L, counts.getValue("ocrExtraInferences"))
        for (confidence in listOf(0.25f, 0.75f, 0.90f, Float.NaN)) {
            tracked { DigitRecognition(7, "7", confidence, "raw", DigitRecognitionStatus.PARSED, 0) }
        }
        for (bucket in listOf("Below75", "75To89", "90Plus", "Unknown")) {
            assertEquals(1L, counts.getValue("ocrParsedConfidence$bucket"))
        }
    }
}
