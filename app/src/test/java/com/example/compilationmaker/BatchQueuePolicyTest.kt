package com.example.compilationmaker

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class BatchQueuePolicyTest {
    @Test fun cancellationCannotReplaceWorkerResultsRegardlessOfDeliveryOrder() {
        val cancelled = BatchResult(BatchOutcome.CANCELLED, "Batch cancelled")
        val saved = BatchResult(BatchOutcome.SAVED, "Saved")
        val unreadable = BatchResult(BatchOutcome.NO_MATCHES, "Check area", true)
        val failed = BatchResult(BatchOutcome.FAILED, "Permission denied")
        assertEquals(cancelled, resolveBatchResult(null, cancelled, observer = true))
        for (result in listOf(saved, unreadable, failed)) {
            assertEquals(result, resolveBatchResult(result, cancelled, observer = true))
            assertEquals(result, resolveBatchResult(cancelled, result, observer = false))
        }
        assertEquals(saved, resolveBatchResult(saved, failed, observer = false))
    }

    @Test fun retriesKeepProgressPerItemAndReserveCompletionForADurableOutcome() {
        val floor = BatchProgressFloor()
        val first = UUID.randomUUID()
        val next = UUID.randomUUID()
        assertEquals(70, floor.progress(first, 70).percent)
        assertEquals(70, floor.progress(first, 0).percent)
        assertEquals(15, floor.progress(next, 15).percent)
        assertEquals(70, floor.progress(first, 29).percent)
        assertEquals(99, floor.progress(first, 100).percent)
        assertEquals(100, floor.progress(first, 0, BatchResult(BatchOutcome.SAVED, "Saved")).percent)
        assertEquals(15, floor.progress(next, 0).percent)
    }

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
