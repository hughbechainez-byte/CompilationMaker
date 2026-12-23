package com.hughbechainez.numberchangedetector.scanner

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ScanLaneResourcesTest {
    private val closed = mutableListOf<String>()

    private fun resource(name: String, failure: Throwable? = null) = AutoCloseable {
        closed.add(name)
        if (failure != null) throw failure
    }

    @Test fun failedThirdLaneReleasesItsSamplerAndEveryEarlierOwnedResource() {
        val openFailure = IllegalStateException("recognizer setup failed")
        val caught = runCatching {
            ScanLaneResources().use {
                it.own(resource("sampler 2"))
                it.own(resource("recognizer 2"))
                it.own(resource("sampler 3"))
                throw openFailure
            }
        }.exceptionOrNull()
        assertSame(openFailure, caught)
        assertEquals(listOf("sampler 3", "recognizer 2", "sampler 2"), closed)
    }

    @Test fun cancellationPreservesCauseAndReleasesSamplersEvenWhenRecognizerCloseFails() {
        val cancellation = CancellationException("cancelled")
        val closeFailure = IllegalStateException("close failed")
        val caught = runCatching {
            ScanLaneResources().use {
                it.own(resource("sampler"))
                it.own(resource("recognizer", closeFailure))
                throw cancellation
            }
        }.exceptionOrNull()
        assertSame(cancellation, caught)
        assertSame(closeFailure, cancellation.suppressed.single())
        assertEquals(listOf("recognizer", "sampler"), closed)
    }

    @Test fun successClosesOnlyOwnedResourcesOnce() {
        val borrowed = resource("base lane")
        val resources = ScanLaneResources()
        val result = resources.use {
            it.own(resource("sampler"))
            it.own(resource("recognizer"))
            borrowed
        }
        resources.close()
        assertSame(borrowed, result)
        assertEquals(listOf("recognizer", "sampler"), closed)
    }
}
