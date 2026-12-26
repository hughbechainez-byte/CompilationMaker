package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext

internal fun isSingleLaneIndexedFast(profile: ScanProfile, indexed: Boolean, lanes: Int): Boolean =
    profile == ScanProfile.FAST && indexed && lanes == 1

// Keep the FAST-only exact pixel policy independent of lookahead eligibility.
internal fun allowCoarseLookahead(profile: ScanProfile, indexed: Boolean, lanes: Int): Boolean =
    indexed && lanes == 1 && (profile == ScanProfile.FAST || profile == ScanProfile.FAST_REUSE)

/** One ordered read per lane. A completed missing frame is still a completed read. */
internal class CoarseLookahead<T : AutoCloseable>(
    private val scope: CoroutineScope,
    private val fetch: suspend (Long) -> T?
) {
    private var pending: Deferred<Unit>? = null
    private var requestedMs = 0L
    private var ready: T? = null

    fun start(timeMs: Long) {
        check(pending == null)
        requestedMs = timeMs
        pending = scope.async(Dispatchers.IO) { ready = fetch(timeMs) }
    }

    suspend fun read(timeMs: Long): T? {
        // Keep ownership in this slot even if a first or post-miss read is cancelled.
        if (pending == null) start(timeMs)
        val task = checkNotNull(pending)
        check(requestedMs == timeMs)
        task.await()
        pending = null
        return ready.also { ready = null }
    }

    suspend fun discard() {
        val task = pending ?: return
        // Wait for any native read to finish before closing the ROI or its sampler.
        withContext(NonCancellable) {
            task.cancelAndJoin()
            ready?.close()
            ready = null
            pending = null
        }
    }
}
