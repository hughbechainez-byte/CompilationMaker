package com.hughbechainez.numberchangedetector.scanner

/** Register each owned sampler and recognizer before the next fallible setup step. */
internal class ScanLaneResources : AutoCloseable {
    private val acquired = ArrayList<AutoCloseable>(4)

    fun <T : AutoCloseable> own(resource: T): T = resource.also { acquired.add(it) }

    override fun close() {
        // At most two extra lanes. Nested use preserves the original failure even if
        // closing a recognizer fails, and still releases its sampler and earlier lanes.
        // Outermost use closes last, so nest in acquisition order.
        if (acquired.isNotEmpty()) acquired.removeAt(0).use { close() }
    }
}
