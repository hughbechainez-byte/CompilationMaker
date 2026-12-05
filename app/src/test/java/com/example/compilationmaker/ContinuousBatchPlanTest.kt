package com.example.compilationmaker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ContinuousBatchPlanTest {
    private val items = (1..5).map { BatchItem(UUID.randomUUID(),"content://test/$it","Video $it","/test/$it.mp4") }
    private val plan = BatchPlan("123-batch",items,"{}","FAST",0,0,0)

    @Test fun newBatchPersistsOneStableWorkerIdentity() {
        val restored = BatchPlan.parse(plan.json())
        assertTrue(restored.continuous)
        assertEquals(plan.workerId,restored.workerId)
        assertEquals(items,restored.items)
        assertFalse(items.any { it.id == restored.workerId })
    }

    @Test fun legacyPlansKeepOriginalWorkerMapping() {
        val oldJson = JSONObject(plan.json()).apply { remove("continuous") }.toString()
        assertFalse(BatchPlan.parse(oldJson).continuous)
    }

    @Test fun completedItemAndPartialNextItemAggregateCorrectly() {
        val saved = ItemProgress(100,BatchResult(BatchOutcome.SAVED,"ready"))
        assertEquals(30,batchPercent(listOf(saved,ItemProgress(50),ItemProgress(0),ItemProgress(0),ItemProgress(0))))
    }
}
