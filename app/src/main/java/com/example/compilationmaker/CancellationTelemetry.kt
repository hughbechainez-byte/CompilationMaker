package com.example.compilationmaker

import androidx.work.WorkInfo

/** WorkManager signals app cancellation, not the specific UI control or actual actor. */
internal fun cancellationOriginForStopReason(code: Int?): String = when (code) {
    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "app_requested"
    WorkInfo.STOP_REASON_USER -> "system_reported_user"
    WorkInfo.STOP_REASON_PREEMPT, WorkInfo.STOP_REASON_TIMEOUT, WorkInfo.STOP_REASON_DEVICE_STATE,
    WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW, WorkInfo.STOP_REASON_CONSTRAINT_CHARGING,
    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY, WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE,
    WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW, WorkInfo.STOP_REASON_QUOTA,
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION, WorkInfo.STOP_REASON_APP_STANDBY,
    WorkInfo.STOP_REASON_SYSTEM_PROCESSING, WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED,
    WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> "workmanager_or_system"
    else -> "unknown"
}
