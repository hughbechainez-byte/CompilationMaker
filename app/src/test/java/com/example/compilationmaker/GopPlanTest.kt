package com.example.compilationmaker

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GopPlanTest {
    private val normal = GopWindow(SegmentWindow(1_500, 9_500), 2_000_000, 9_000_000)

    @Test fun partitionNeverMovesSemanticEdges() {
        val plan = GopPlan(listOf(normal), true)
        assertEquals("eligible", plan.candidate())
        assertEquals(7_000_000L, plan.interiorUs)
        assertEquals(8_000_000L, plan.durationUs)
        assertEquals(listOf(
            GopPiece(SegmentWindow(1_500, 2_000), false),
            GopPiece(SegmentWindow(2_000, 9_000), true),
            GopPiece(SegmentWindow(9_000, 9_500), false)
        ), normal.pieces())
        assertEquals("reorder_or_profile_unknown", GopPlan(listOf(normal), false).candidate())
        assertEquals("sub_ms_sync", GopPlan(listOf(normal.copy(nextSyncUs = 2_000_001)), true).candidate())
        assertNull(normal.copy(lastSyncUs = 8_999_999).pieces())
    }

    @Test fun rejectMissingSyncLongGopAndExcessiveSetup() {
        for (row in listOf(normal.copy(nextSyncUs = -1L), normal.copy(lastSyncUs = -1L),
            normal.copy(lastSyncUs = normal.nextSyncUs), normal.copy(nextSyncUs = 10_000_000L))) {
            assertEquals("no_full_gop", GopPlan(listOf(row), true).candidate())
            assertNull(row.pieces())
        }
        assertEquals("edge_setup_cost", GopPlan(List(25) { normal }, true).candidate())
        val near = normal.copy(cut = SegmentWindow(1_999, 9_001))
        assertEquals("edge_setup_cost", GopPlan(listOf(near), true).candidate())
        assertFalse(near.aligned)
    }

    @Test fun directSurfaceRequiresPositiveStartAndAndroid12() {
        val plan = GopPlan(listOf(normal), false)
        assertTrue(plan.allowShortDirect(31))
        assertFalse(plan.allowShortDirect(30))
        assertFalse(GopPlan(listOf(normal.copy(cut = SegmentWindow(0, 9_500))), true).allowShortDirect(34))
        val aligned = normal.copy(cut = SegmentWindow(2_000, 9_000))
        assertEquals("aligned", GopPlan(listOf(aligned), false).candidate())
        assertFalse(GopPlan(listOf(aligned), false).allowShortDirect(35))
        assertFalse(GopPlan(listOf(normal.copy(cut = SegmentWindow(5_000, 9_500))), true).allowShortDirect(35))
    }

    @Test fun hybridProbeIsLimitedToLongJobsWhereAllCutsNeedPrefixes() {
        val rows = List(3) { i ->
            val base = i * 50_000L
            GopWindow(SegmentWindow(base + 1_500L, base + 43_000L),
                base * 1000 + 2_000_000L, base * 1000 + 43_000_000L)
        }
        assertEquals(SegmentWindow(1_500, 2_000), GopPlan(rows, false).trimProbe())
        assertNull(GopPlan(rows.take(2), false).trimProbe())
        assertNull(GopPlan(rows + normal.copy(cut = SegmentWindow(2_000, 9_000)), false).trimProbe())
        assertNull(GopPlan(listOf(normal), true).trimProbe())
    }

    @Test fun copiedConcatDoesNotReclassifyEncodedFramesOrUnknownSpans() {
        fun result(method: String) = JSONObject().put("muxedVideoPackets", 300)
            .put("muxedVideoBytes", 240_000L).put("lastStageVideoMethod", "copy")
            .apply { attributeVideo(method, 5_000L) }
        assertEquals(0L, result("transcoded").getLong("copiedVideoPackets"))
        assertEquals(300L, result("transcoded").getLong("encodedVideoPackets"))
        assertEquals(240_000L, result("transcoded").getLong("encodedVideoBytes"))
        assertEquals(5_000_000L, result("copy").getLong("copiedVideoDurationUs"))
        assertEquals(0L, result("copy").getLong("encodedVideoBytes"))
        for (method in listOf("unknown", "mixed", "verified_reuse")) {
            assertFalse(result(method).has("copiedVideoBytes"))
            assertFalse(result(method).has("encodedVideoPackets"))
        }
    }
}
