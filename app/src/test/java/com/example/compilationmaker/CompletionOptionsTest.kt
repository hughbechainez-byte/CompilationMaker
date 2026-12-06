package com.example.compilationmaker

import org.junit.Assert.*
import org.junit.Test

class CompletionOptionsTest {
    @Test fun defaultKeepsOriginalAndRequiresManualSaving() {
        assertFalse(CompletionOptions().autoSave)
        assertFalse(CompletionOptions().autoDelete)
    }
    @Test fun deletionRequiresSavingAndVerifiedConfirmedOutput() {
        val enabled = CompletionOptions().withDelete(true)
        assertTrue(enabled.autoSave)
        assertTrue(enabled.mayDelete(true,true))
        assertFalse(enabled.mayDelete(false,true))
        assertFalse(enabled.mayDelete(true,false))
        assertFalse(enabled.withSave(false).autoDelete)
        assertFalse(enabled.withDelete(false).mayDelete(true,true))
    }
    @Test fun completionReceiptRoundTrips() {
        val row = CompletionReceipt("id","content://source/1","/tmp/file.mp4","content://media/external/video/media/2",100,500,true,"pending")
        assertEquals(row,CompletionReceipt.parse(row.json()))
    }
}
