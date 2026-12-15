package com.example.compilationmaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LabPerformanceReferenceTest {
    private val context = LabTimingContext("Fixture A", "Device A", "0.17.85")
    private val ids = setOf("a", "b")
    private val a = LabTiming("a", context, 120L, 5)
    private val b = LabTiming("b", context, 110L, 5)

    @Test fun completeMatchedGroupShowsWinnerAndContext() {
        val reference = selectLabReference(ids, context, listOf(a, b))
        assertEquals(setOf("b"), reference?.winners)
        val note = formatLabReference(reference) { it.uppercase() }
        for (value in listOf("Fastest: B", "110 ms", "Fixture A", "Device A", "0.17.85")) {
            assertTrue(note.contains(value))
        }
    }

    @Test fun rejectsMissingMixedDuplicateInvalidAndInsufficientRows() {
        assertNull(selectLabReference(ids, context, listOf(a)))
        assertNull(selectLabReference(ids, context, listOf(a, b.copy(context = context.copy(device = "Device B")))))
        assertNull(selectLabReference(ids, context, listOf(a, b, b)))
        assertNull(selectLabReference(ids, context, listOf(a, b.copy(medianMs = 0))))
        assertNull(selectLabReference(ids, context, listOf(a, b.copy(runs = 1))))
    }

    @Test fun labelsTiesRatherThanInventingOrder() {
        val reference = selectLabReference(ids, context, listOf(a, b.copy(medianMs = a.medianMs)))
        assertEquals(ids, reference?.winners)
        assertTrue(formatLabReference(reference) { it }.contains("Fastest tie: a, b"))
    }
}
