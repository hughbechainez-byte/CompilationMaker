package com.example.compilationmaker

internal data class HybridClipJob(
    val index: Int,
    val segment: SegmentWindow,
    val fileName: String
)

internal enum class HybridStop {
    Success,
    ClipFailure,
    ConcatFailure,
    DurationFailure,
    Cancelled
}

internal fun planHybridConcat(segments: List<SegmentWindow>): List<HybridClipJob>? {
    if (segments.size < 2 || segments.any { it.startMs < 0L || it.endMs <= it.startMs }) return null
    return segments.mapIndexed { index, segment ->
        HybridClipJob(index, segment, "clip-${index.toString().padStart(2, '0')}.mp4")
    }
}

internal fun hybridEvents(
    clipCount: Int,
    stop: HybridStop,
    failedIndex: Int? = null
): List<String> {
    require(clipCount >= 2)
    val events = ArrayList<String>()
    for (index in 0 until clipCount) {
        events += "hybrid_clip_started"
        if (stop == HybridStop.ClipFailure && index == failedIndex) break
        if (stop == HybridStop.Cancelled && index == failedIndex) break
        events += "hybrid_clip_completed"
    }
    when (stop) {
        HybridStop.Success -> events += "hybrid_concat_completed"
        HybridStop.ClipFailure, HybridStop.ConcatFailure, HybridStop.DurationFailure -> events += "hybrid_multi_fallback"
        HybridStop.Cancelled -> Unit
    }
    return events
}

internal fun filesToDelete(
    tempNames: List<String>,
    stop: HybridStop,
    outputName: String
): List<String> = if (stop == HybridStop.Success) tempNames else tempNames + outputName
