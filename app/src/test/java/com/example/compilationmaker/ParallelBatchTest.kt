package com.example.compilationmaker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ParallelBatchTest {
    private val items = (1..5).map { BatchItem(UUID.randomUUID(),"content://source/$it","Video $it","/tmp/$it.mp4") }
    private val plan = BatchPlan("parallel",items,"{}","FAST",0,0,0)

    @Test fun newPlansUseTwoLanesAndOldPlansRemainSequential() {
        assertEquals(2,BatchPlan.parse(plan.json()).laneCount)
        val legacy = JSONObject(plan.json()).apply { remove("parallelism") }.toString()
        assertEquals(1,BatchPlan.parse(legacy).laneCount)
        assertEquals(1,plan.copy(parallelism=1).laneCount)
        assertEquals(2,plan.copy(parallelism=50).laneCount)
        assertEquals(1,plan.copy(items=items.take(1)).laneCount)
    }

    @Test fun concurrentProgressIsAggregatedAndRoundTrips() {
        val active = listOf(LiveBatchItem(items[1].id,50,"scan"),LiveBatchItem(items[2].id,25,"export"))
        assertEquals(active,decodeLiveBatchItems(encodeLiveBatchItems(active)))
        assertEquals(35,parallelBatchPercent(5,1,active))
        assertEquals(100,parallelBatchPercent(5,5,emptyList()))
        assertEquals(0,parallelBatchPercent(0,0,emptyList()))
    }
}
