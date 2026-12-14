package com.example.compilationmaker

import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class CancellationTelemetryTest {
    @Test fun distinguishesKnownOriginsWithoutGuessingFromExceptions() {
        assertEquals("app_requested", cancellationOriginForStopReason(WorkInfo.STOP_REASON_CANCELLED_BY_APP))
        assertEquals("system_reported_user", cancellationOriginForStopReason(WorkInfo.STOP_REASON_USER))
        assertEquals("workmanager_or_system", cancellationOriginForStopReason(WorkInfo.STOP_REASON_TIMEOUT))
        assertEquals("unknown", cancellationOriginForStopReason(WorkInfo.STOP_REASON_NOT_STOPPED))
        assertEquals("unknown", cancellationOriginForStopReason(null))
        assertEquals("unknown", cancellationOriginForStopReason(999))
    }
}
