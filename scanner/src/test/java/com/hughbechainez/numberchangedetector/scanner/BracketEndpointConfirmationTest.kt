package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BracketEndpointConfirmationTest {
    @Test fun interiorEndpointNeedsPersistenceButCannotMoveTheCandidate() = runBlocking {
        val requests = mutableListOf<Long>()
        suspend fun locate(evidence: BracketEndpointEvidence?, matching: Set<Long>): Int? =
            findFirstPersistentBoundary(
                searchStart = 0,
                searchEnd = 2,
                sourceLastIndex = 2,
                confirmBracketEndpoint = {
                    confirmsBracketEndpoint(30_000, evidence) { pts ->
                        requests += pts
                        if (pts in matching) BoundaryRead.Target else BoundaryRead.NotTarget
                    }
                },
                probeAt = { if (it == 2) BoundaryRead.Target else BoundaryRead.NotTarget }
            )
        assertEquals(2, locate(null, emptySet()))
        val post = BracketEndpointEvidence(listOf(30_016, 30_032, 30_048), false)
        assertNull(locate(post, setOf(30_048)))
        assertEquals(listOf(30_016L, 30_032L), requests)
        assertEquals(2, locate(post, setOf(30_032)))
        assertEquals(2, locate(BracketEndpointEvidence(emptyList(), true), emptySet()))
        assertEquals(2, locate(BracketEndpointEvidence(listOf(30_016), false), emptySet()))
    }

    @Test fun fallbackOrDecodeFailureCannotDisprovePublishedEndpoint() = runBlocking {
        assertEquals(1, findFirstPersistentBoundary(0, 1, 1) {
            if (it == 1) BoundaryRead.Target else BoundaryRead.NotTarget
        })
        assertEquals(true, confirmsBracketEndpoint(30_000,
            BracketEndpointEvidence(listOf(30_016, 30_032), false)) { pts ->
                if (pts == 30_016L) BoundaryRead.NotTarget else null
            })
    }
}
