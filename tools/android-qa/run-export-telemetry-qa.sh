#!/usr/bin/env bash
# Run the exact/requested-copy export telemetry smoke test on a disposable emulator.
set -euo pipefail
if [[ $# -ne 1 || -z ${ANDROID_SERIAL:-} ]]; then
  echo 'Usage: ANDROID_SERIAL=emulator-XXXX bash tools/android-qa/run-export-telemetry-qa.sh /path/synthetic-exact-gop60.mp4' >&2
  exit 2
fi
[[ $ANDROID_SERIAL == emulator-* && -f $1 ]]
a() { adb -s "$ANDROID_SERIAL" "$@"; }
[[ $(a shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(a shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
a shell mkdir -p /data/local/tmp/CompilationQA
a push "$1" /data/local/tmp/CompilationQA/synthetic-exact-gop60.mp4
report=$(mktemp)
trap 'rm -f -- "$report"' EXIT
a shell am instrument --user 0 -w -r -e class com.example.compilationmaker.ExportTelemetryInstrumentationTest \
  com.hughbechainez.compilationmaker.test/androidx.test.runner.AndroidJUnitRunner | tee "$report"
grep -Eq 'OK \(1 test\)' "$report"
