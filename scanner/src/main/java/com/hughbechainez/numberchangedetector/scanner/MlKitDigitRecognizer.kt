package com.hughbechainez.numberchangedetector.scanner

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

internal fun binarizeInPlace(pixels: IntArray, luma: IntArray) =
    binarizeInPlace(pixels, luma, pixels.size)

internal fun binarizeInPlace(pixels: IntArray, luma: IntArray, length: Int) {
    require(pixels.isNotEmpty() && pixels.size == luma.size)
    require(length in 1..pixels.size)
    var total = 0L
    for (index in 0 until length) {
        val pixel = pixels[index]
        val value = (((pixel shr 16) and 0xff) * 30 + ((pixel shr 8) and 0xff) * 59 +
            (pixel and 0xff) * 11) / 100
        luma[index] = value
        total += value
    }
    val threshold = (total / length).toInt()
    for (index in 0 until length) {
        pixels[index] = if (luma[index] >= threshold) 0xffffffff.toInt() else 0xff000000.toInt()
    }
}

data class RecognitionBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

class MlKitDigitRecognizer : DigitRecognizer {
    private val gate = Mutex()
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val inFlight = AtomicInteger(0)
    private var binarizePixels = IntArray(0)
    private var binarizeLuma = IntArray(0)
    private var closed = false
    override var inferenceCount: Int = 0
        private set

    suspend fun awaitIdle() {
        withContext(NonCancellable) {
            withTimeoutOrNull(OCR_IDLE_TIMEOUT_MS) {
                while (inFlight.get() != 0) delay(OCR_IDLE_POLL_MS)
            }
        }
    }

    override suspend fun recognize(bitmap: Bitmap, aggressive: Boolean): DigitRecognition =
        recognizeMeasured(bitmap, aggressive, { _, _ -> })

    internal suspend fun recognizeMeasured(
        bitmap: Bitmap, aggressive: Boolean, count: (String, Long) -> Unit,
        thresholdRequest: ThresholdMemo.Request? = null
    ): DigitRecognition {
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        gate.lock()
        try {
            count("ocrGateWaitMs", android.os.SystemClock.elapsedRealtime() - queuedAt)
            return recognizeLocked(bitmap, aggressive, count, thresholdRequest)
        } finally {
            gate.unlock()
        }
    }

    private suspend fun recognizeLocked(
        bitmap: Bitmap, aggressive: Boolean, count: (String, Long) -> Unit,
        thresholdRequest: ThresholdMemo.Request? = null
    ): DigitRecognition {
        check(!closed) { "Digit recognizer is closed" }
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0)

        val raw = recognizeOnce(bitmap, "raw", count)
        if (raw.value != null) return adjudicate(raw, bitmap)
        if (!aggressive || raw.status == DigitRecognitionStatus.TIMEOUT || raw.status == DigitRecognitionStatus.OCR_FAILURE) {
            return raw
        }
        // Read once for both the flat-frame check and the threshold pass.
        val length = bitmap.width * bitmap.height
        if (binarizePixels.size < length) {
            binarizePixels = IntArray(length)
            binarizeLuma = IntArray(length)
        }
        bitmap.getPixels(binarizePixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        if (shouldSkipAggressiveBinarize(coarseLumaThumb(binarizePixels, bitmap.width, bitmap.height))) return raw
        binarizeInPlace(binarizePixels, binarizeLuma, length)
        val retry = thresholdRequest?.takeIf { raw.status == DigitRecognitionStatus.NO_TEXT }
        if (retry != null) {
            count("thresholdMemoChecks", 1L)
            val match = retry.memo.match(bitmap.width, bitmap.height, binarizePixels, retry.provider, retry.exact)
            if (match != null) {
                count("thresholdMemoHits", 1L)
                return match.copy(elapsedMs = raw.elapsedMs)
            }
        }

        val threshold = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        return try {
            threshold.setPixels(binarizePixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val enhanced = recognizeOnce(threshold, "adaptive-threshold", count)
            if (retry != null) retry.memo.observe(retry.timeMs, enhanced)
            if (enhanced.value != null) adjudicate(enhanced, threshold) else betterOf(raw, enhanced)
        } finally {
            if (!threshold.isRecycled) threshold.recycle()
        }
    }

    private suspend fun recognizeOnce(
        bitmap: Bitmap, branch: String, count: (String, Long) -> Unit
    ): DigitRecognition {
        val started = android.os.SystemClock.elapsedRealtime()
        val borrowCallerBitmap = bitmap.config == Bitmap.Config.ARGB_8888 && !bitmap.isRecycled
        val inputBitmap = if (borrowCallerBitmap) bitmap else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: return DigitRecognition(null, "", 0f, branch, DigitRecognitionStatus.INVALID_FRAME, 0L)
        }
        val inputImage = try {
            InputImage.fromBitmap(inputBitmap, 0)
        } catch (failure: Exception) {
            if (!borrowCallerBitmap && !inputBitmap.isRecycled) inputBitmap.recycle()
            throw failure
        }
        inFlight.incrementAndGet()
        val submitted = android.os.SystemClock.elapsedRealtime()
        val task = try {
            recognizer.process(inputImage)
        } catch (failure: Throwable) {
            inFlight.decrementAndGet()
            if (!borrowCallerBitmap && !inputBitmap.isRecycled) inputBitmap.recycle()
            throw failure
        }
        inferenceCount++
        try {
            task.addOnCompleteListener(completionExecutor) {
                if (!borrowCallerBitmap && !inputBitmap.isRecycled) inputBitmap.recycle()
                inFlight.decrementAndGet()
            }
        } catch (failure: Throwable) {
            inFlight.decrementAndGet()
            if (!borrowCallerBitmap && !inputBitmap.isRecycled) inputBitmap.recycle()
            throw failure
        }
        val text = try {
            withTimeout(OCR_TIMEOUT_MS) { awaitTask(task) }
        } catch (_: TimeoutCancellationException) {
            return DigitRecognition(
                null,
                "",
                0f,
                branch,
                DigitRecognitionStatus.TIMEOUT,
                android.os.SystemClock.elapsedRealtime() - started
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return DigitRecognition(
                null,
                failure.message.orEmpty(),
                0f,
                branch,
                DigitRecognitionStatus.OCR_FAILURE,
                android.os.SystemClock.elapsedRealtime() - started
            )
        } finally {
            // Includes submission, ML Kit's internal queue and resumption. No image data is retained.
            val elapsed = android.os.SystemClock.elapsedRealtime() - submitted
            count(if (branch == "raw") "ocrRawTaskMs" else "ocrThresholdTaskMs", elapsed)
            if (elapsed >= 500) count("ocrTasksAtLeast500Ms", 1L)
        }

        val parsed = parse(text)
        val status = when {
            parsed.value != null -> DigitRecognitionStatus.PARSED
            text.text.isBlank() -> DigitRecognitionStatus.NO_TEXT
            else -> DigitRecognitionStatus.NO_VALID_INTEGER
        }
        return DigitRecognition(
            value = parsed.value,
            rawText = text.text.trim(),
            confidence = parsed.confidence,
            branch = branch,
            status = status,
            elapsedMs = android.os.SystemClock.elapsedRealtime() - started,
            bounds = parsed.bounds
        )
    }

    private data class Parsed(val value: Int?, val confidence: Float, val bounds: RecognitionBounds?)

    private fun parse(text: Text): Parsed {
        val pattern = COUNTER_PATTERN
        val matches = ArrayList<Parsed>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val lineText = line.text.trim()
                if (lineText.matches(pattern)) {
                    matches += Parsed(
                        lineText.toInt(),
                        actualConfidence(line.confidence) ?: elementConfidence(line) ?: DEFAULT_CONFIDENCE,
                        line.boundingBox?.let { RecognitionBounds(it.left, it.top, it.right, it.bottom) }
                    )
                    continue
                }
                line.elements.filter { it.text.trim().matches(pattern) }.forEach { element ->
                    matches += Parsed(
                        element.text.trim().toInt(),
                        actualConfidence(element.confidence) ?: DEFAULT_CONFIDENCE,
                        element.boundingBox?.let { RecognitionBounds(it.left, it.top, it.right, it.bottom) }
                    )
                }
            }
        }
        return matches.maxByOrNull { it.confidence } ?: Parsed(null, 0f, null)
    }

    private fun elementConfidence(line: Text.Line): Float? =
        line.elements.mapNotNull { actualConfidence(it.confidence) }.minOrNull()

    private fun actualConfidence(value: Float): Float? = value.takeIf { it.isFinite() && it in 0f..1f }

    private fun adjudicate(recognition: DigitRecognition, source: Bitmap): DigitRecognition {
        if (!shouldAdjudicateSixOrNine(recognition.value)) return recognition
        val plane = extractTopologyLuma(source, recognition.bounds)
        val topology = plane?.let { classifySixOrNine(it.values, it.width, it.height) }
        val corrected = when (topology?.decision) {
            SixNineDecision.SIX -> 6
            SixNineDecision.NINE -> 9
            else -> recognition.value
        }
        return recognition.copy(
            value = corrected,
            confidence = max(recognition.confidence, topology?.confidence ?: 0f),
            topologyDecision = topology?.decision
        )
    }

    private fun betterOf(first: DigitRecognition, second: DigitRecognition): DigitRecognition = when {
        second.value != null -> second
        first.status == DigitRecognitionStatus.NO_TEXT && second.status != DigitRecognitionStatus.NO_TEXT -> second
        else -> first
    }

    private suspend fun awaitTask(task: Task<Text>): Text = suspendCancellableCoroutine { continuation ->
        val terminal = AtomicBoolean(false)
        task.addOnSuccessListener(completionExecutor) { result ->
            if (terminal.compareAndSet(false, true) && continuation.isActive) continuation.resume(result)
        }.addOnFailureListener(completionExecutor) { failure ->
            if (terminal.compareAndSet(false, true) && continuation.isActive) continuation.resumeWithException(failure)
        }.addOnCanceledListener(completionExecutor) {
            if (terminal.compareAndSet(false, true) && continuation.isActive) {
                continuation.cancel(CancellationException("ML Kit OCR task cancelled"))
            }
        }
        continuation.invokeOnCancellation { terminal.compareAndSet(false, true) }
    }

    override fun close() {
        if (closed) return
        closed = true
        recognizer.close()
    }

    private companion object {
        // These callbacks only release task ownership or resume the calling coroutine.
        // Avoid an extra trip through the main looper while PiP or progress UI is busy.
        val completionExecutor = Executor { it.run() }
        val COUNTER_PATTERN = Regex("^[0-9]{1,3}$")
        const val OCR_TIMEOUT_MS = 5_000L
        const val OCR_IDLE_TIMEOUT_MS = 1_000L
        const val OCR_IDLE_POLL_MS = 10L
        const val DEFAULT_CONFIDENCE = 0.75f
    }
}

private data class LumaPlane(val values: IntArray, val width: Int, val height: Int)

private fun extractTopologyLuma(source: Bitmap, bounds: RecognitionBounds?): LumaPlane? {
    if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
    val base = bounds?.takeIf { it.width > 0 && it.height > 0 }
        ?: RecognitionBounds(0, 0, source.width, source.height)
    val padX = max(2, (base.width * 0.16f).toInt())
    val padY = max(2, (base.height * 0.16f).toInt())
    val left = (base.left - padX).coerceIn(0, source.width - 1)
    val top = (base.top - padY).coerceIn(0, source.height - 1)
    val right = (base.right + padX).coerceIn(left + 1, source.width)
    val bottom = (base.bottom + padY).coerceIn(top + 1, source.height)
    val width = right - left
    val height = bottom - top
    if (width < 4 || height < 6) return null
    val pixels = IntArray(width * height)
    source.getPixels(pixels, 0, width, left, top, width, height)
    val luma = IntArray(pixels.size) { index ->
        val pixel = pixels[index]
        (((pixel shr 16) and 0xff) * 30 + ((pixel shr 8) and 0xff) * 59 + (pixel and 0xff) * 11) / 100
    }
    return LumaPlane(luma, width, height)
}
