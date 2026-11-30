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
device shell mkdir -p /sdcard/Movies/CompilationQA
for name in Batch_Match.mp4 Batch_Empty.mp4; do
    device push "$fixtures/$name" "/sdcard/Movies/CompilationQA/$name"
    device shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Movies/CompilationQA/$name" >/dev/null
done
for attempt in $(seq 1 30); do
    indexed=$(device shell content query --uri content://media/external/video/media --projection _display_name)
    if [[ "$indexed" == *Batch_Match.mp4* && "$indexed" == *Batch_Empty.mp4* ]]; then break; fi
    sleep 1
done
device shell input keyevent KEYCODE_WAKEUP
device shell wm dismiss-keyguard
device logcat -c
report=$(mktemp)
device shell am instrument -w -r -e class com.example.compilationmaker.BatchScanRegressionTest \
    com.hughbechainez.compilationmaker.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"
device logcat -d -s BatchScanQA:I
grep -Eq 'OK \(2 tests\)' "$report"
