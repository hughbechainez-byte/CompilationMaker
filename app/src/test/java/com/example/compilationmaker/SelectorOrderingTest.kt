package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Test

class SelectorOrderingTest {
    @Test fun ordersFastestFirstWithStableTiesAndUnmeasuredLast() {
        val choices = listOf("unused", "slow", "tie-a", "tie-b", "invalid", "fast")
        val measured = mapOf("slow" to 300L, "tie-a" to 200L, "tie-b" to 200L,
            "fast" to 100L, "invalid" to 0L)
        assertEquals(listOf("fast", "tie-a", "tie-b", "slow", "unused", "invalid"),
            orderSelectorOptions(choices, measured) { it })
        assertEquals(choices, orderSelectorOptions(choices, emptyMap()) { it })
    }

    @Test fun restoresPreferencesByIdAfterDisplayReorder() {
        val options = listOf("HYPER_10", "FAST", "FAST_REUSE")
        assertEquals(1, selectorPosition(options, "FAST", "FAST_REUSE") { it })
        assertEquals(2, selectorPosition(options, "removed-profile", "FAST_REUSE") { it })
        assertEquals(2, selectorPosition(options, null, "FAST_REUSE") { it })
    }

    @Test fun restoresOldEnumOrdinalRegardlessOfDisplayPosition() {
        val options = listOf(ExportQuality.High, ExportQuality.Low, ExportQuality.Medium)
        assertEquals(2, selectorPosition(options, ExportQuality.Medium.ordinal, ExportQuality.Low.ordinal) { it.ordinal })
        assertEquals(1, selectorPosition(options, null, ExportQuality.Low.ordinal) { it.ordinal })
    }
}
