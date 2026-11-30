#!/usr/bin/env bash
set -euo pipefail
apk=$1
tests=$2
fixtures=$3
serial_args=()
if [[ -n "${ANDROID_SERIAL:-}" ]]; then serial_args=(-s "$ANDROID_SERIAL"); fi
device() { adb "${serial_args[@]}" "$@"; }
device install -r -g "$apk"
device install -r -g "$tests"
device shell pm clear com.hughbechainez.compilationmaker >/dev/null
device shell pm grant com.hughbechainez.compilationmaker android.permission.READ_MEDIA_VIDEO
device shell pm grant com.hughbechainez.compilationmaker android.permission.POST_NOTIFICATIONS
device shell mkdir -p /data/local/tmp/CompilationQA
for name in Batch_Match.mp4 Batch_Empty.mp4; do
    device push "$fixtures/$name" "/data/local/tmp/CompilationQA/$name"
done
device shell settings put system screen_off_timeout 1800000
device shell svc power stayon true
device shell input keyevent KEYCODE_WAKEUP
device shell wm dismiss-keyguard
device logcat -c
report=$(mktemp)
device shell am instrument -w -r -e class com.example.compilationmaker.BatchScanRegressionTest \
    com.hughbechainez.compilationmaker.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"
device logcat -d -s BatchScanQA:I
if ! grep -Eq 'OK \(3 tests\)' "$report"; then
    device shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp|mShowingLockscreen' || true
    device logcat -d -s AndroidRuntime:E ActivityTaskManager:I WM-WorkerWrapper:E | tail -100
    exit 1
fi
