package com.example.compilationmaker

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class BatchQueuePolicyTest {
    @Test fun durablePlanKeepsOrderIdentityAndSettingsForReplay() {
        val items = (1..3).map { BatchItem(UUID.randomUUID(), "content://source/$it", "Take $it.mp4", "/output/$it.mp4") }
        val plan = BatchPlan("run",items,defaultScanArea.toAreaJson(),"FAST_REUSE",1,0,1)
        assertEquals(plan, BatchPlan.parse(plan.json()))
    }

    @Test fun progressIncludesTheCurrentVideoAndEveryTerminalOutcome() {
        val done = ItemProgress(0,BatchResult(BatchOutcome.NO_MATCHES,"No changes"))
        assertEquals(15,batchPercent(listOf(ItemProgress(45),ItemProgress(0),ItemProgress(0))))
        assertEquals(50,batchPercent(listOf(done,ItemProgress(50),ItemProgress(0))))
        assertEquals(99,batchPercent(listOf(done,done,ItemProgress(100))))
        assertEquals(100,batchPercent(listOf(done,done,done)))
    }

    @Test fun normalizedScanAreaRoundTripsAndMigratesOldClippedFields() {
        assertEquals(defaultScanArea,parseSavedArea(ScanWindow(0f,.8f,.1f,.3f).toAreaJson())?.let {
            it.copy(heightPercent = kotlin.math.round(it.heightPercent*100)/100f)
        })
        val box = ScanWindow(.14f,.62f,.2f,.15f)
        assertEquals(box,parseSavedArea(box.toAreaJson()))
        assertNull(parseSavedArea("""{"xPercent":900}"""))
    }
}
