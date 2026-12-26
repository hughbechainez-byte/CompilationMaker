package com.hughbechainez.numberchangedetector.scanner

/** Per-job distributions. Exact millisecond bins through 5 s, then one saturated bin. */
internal class ScanLatency {
    private class Samples {
        private val bins = IntArray(5_001)
        private var count = 0
        private var aboveLimit = 0

        @Synchronized fun add(ms: Long) {
            if (ms > bins.lastIndex) aboveLimit++
            bins[ms.coerceIn(0L, bins.lastIndex.toLong()).toInt()]++
            count++
        }

        // All sampler and recognizer work has completed by the time a snapshot is requested.
        fun write(prefix: String, output: MutableMap<String, Long>) {
            if (count == 0) return
            fun percentile(p: Int): Long {
                val rank = (count.toLong() * p + 99) / 100
                var seen = 0
                for (i in bins.indices) {
                    seen += bins[i]
                    if (seen >= rank) return i.toLong()
                }
                return bins.lastIndex.toLong()
            }
            output["${prefix}Samples"] = count.toLong()
            output["${prefix}P50Ms"] = percentile(50)
            output["${prefix}P95Ms"] = percentile(95)
            if (aboveLimit > 0) output["${prefix}Over5000Ms"] = aboveLimit.toLong()
        }
    }

    private val raw = Samples()
    private val threshold = Samples()
    private val fetch = Samples()

    private var active = 0L
    private var peak = 0L

    @Synchronized private fun updateActive(delta: Long) {
        active = (active + delta).coerceAtLeast(0)
        peak = maxOf(peak, active)
    }

    fun record(key: String, elapsed: Long) {
        when (key) {
            "ocrRequestsStarted" -> updateActive(1L)
            // trackOcrRequest emits work exactly once in finally, including failures.
            "ocrWorkMs" -> updateActive(-1L)
            "ocrRawTaskMs" -> raw.add(elapsed)
            "ocrThresholdTaskMs" -> threshold.add(elapsed)
            "frameFetchWorkMs" -> fetch.add(elapsed)
        }
    }

    fun snapshot(): Map<String, Long> = buildMap {
        if (peak > 0) put("peakActiveOcrRequests", peak)
        raw.write("ocrRaw", this)
        threshold.write("ocrThreshold", this)
        fetch.write("frameFetch", this)
    }
}
