package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CancellationException

/** One request can invoke the recognizer backend more than once, or not at all. */
internal suspend fun trackOcrRequest(
    readInferenceCount: () -> Int,
    addInferenceCount: (Int) -> Unit,
    nowMs: () -> Long,
    count: (String, Long) -> Unit,
    recognize: suspend () -> DigitRecognition
): DigitRecognition {
    val before = readInferenceCount()
    val started = nowMs()
    count("ocrRequestsStarted", 1L)
    try {
        return recognize().also {
            count("ocrRequestsCompleted", 1L)
            count("ocrStatus_" + it.status.name, 1L)
            if (it.value != null) {
                val bucket = when {
                    it.confidence !in 0f..1f -> "Unknown"
                    it.confidence < 0.75f -> "Below75"
                    it.confidence < 0.90f -> "75To89"
                    else -> "90Plus"
                }
                count("ocrParsedConfidence$bucket", 1L)
            }
        }
    } catch (cancelled: CancellationException) {
        count("ocrRequestsCancelled", 1L)
        throw cancelled
    } catch (failure: Exception) {
        count("ocrRequestsFailed", 1L)
        throw failure
    } finally {
        count("ocrWorkMs", (nowMs() - started).coerceAtLeast(0))
        val inferences = (readInferenceCount() - before).coerceAtLeast(0)
        if (inferences > 1) count("ocrExtraInferences", (inferences - 1).toLong())
        addInferenceCount(inferences)
    }
}
