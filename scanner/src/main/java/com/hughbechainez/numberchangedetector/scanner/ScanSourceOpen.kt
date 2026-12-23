package com.hughbechainez.numberchangedetector.scanner

import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException

enum class SourceOpenIssue(val hint: String) {
    PERMISSION("Access to this video expired. Select it again to allow access."),
    MISSING("This video is unavailable. Check that it is stored locally and select it again."),
    METADATA("The video has no readable duration or dimensions. Check that it plays before scanning."),
    UNREADABLE("Could not open this video. Check that it plays and select a local copy.")
}

class ScanSourceException internal constructor(
    val issue: SourceOpenIssue,
    val attempts: Int,
    cause: Exception
) : IOException(issue.hint, cause)

internal class MissingVideoMetadata : IOException()

/** Keep retries local to opening. A failed retriever is never reused or leaked. */
internal inline fun <T> openScanSource(
    allowDescriptor: Boolean,
    create: () -> T,
    release: (T) -> Unit,
    initialize: (T, Boolean) -> SourceVideoMetadata
): Triple<T, SourceVideoMetadata, Boolean> {
    var descriptor = false
    while (true) {
        val resource = create()
        try {
            val metadata = initialize(resource, descriptor)
            if (metadata.durationMs <= 0 || metadata.encodedWidth <= 0 || metadata.encodedHeight <= 0) {
                throw MissingVideoMetadata()
            }
            return Triple(resource, metadata, descriptor)
        } catch (failure: Throwable) {
            try { release(resource) } catch (closing: Exception) { failure.addSuppressed(closing) }
            if (failure !is Exception || failure is CancellationException) throw failure
            val issue = when (failure) {
                is SecurityException -> SourceOpenIssue.PERMISSION
                is FileNotFoundException -> SourceOpenIssue.MISSING
                is MissingVideoMetadata -> SourceOpenIssue.METADATA
                else -> SourceOpenIssue.UNREADABLE
            }
            if (!allowDescriptor || descriptor || issue == SourceOpenIssue.PERMISSION || issue == SourceOpenIssue.MISSING) {
                throw ScanSourceException(issue, if (descriptor) 2 else 1, failure)
            }
            descriptor = true
        }
    }
}
