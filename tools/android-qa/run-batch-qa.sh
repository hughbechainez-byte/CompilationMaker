#!/usr/bin/env bash
set -euo pipefail
apk=$1
tests=$2
fixtures=$3
serial_args=()
if [[ -n "${ANDROID_SERIAL:-}" ]]; then serial_args=(-s "$ANDROID_SERIAL"); fi
device() { adb "${serial_args[@]}" "$@"; }
# Only the disposable hosted emulator gets the older production APK and seeded settings.
if [[ ${GITHUB_ACTIONS:-} == true ]]; then
    previous="$fixtures/previous.apk"
    curl -fsSL --retry 3 "https://github.com/$GITHUB_REPOSITORY/releases/download/v0.17.90/CompilationMaker-v0.17.90.apk" -o "$previous"
    echo "671902780573ff4c89c9fe8c93bf1c67bf5447c7f37b780fc0f08fd0bef02389  $previous" | sha256sum -c -
    device shell mkdir -p /data/local/tmp/CompilationQA
    # Resample the labeled source to exercise dense PTS and one-second GOPs.
    # These are cadence fixtures, not independent examples of real motion.
    for fps in 30 60; do
        video="$fixtures/upgrade-$fps.mp4"
        ffmpeg -hide_banner -loglevel error -nostdin -y -i "$fixtures/Batch_Match.mp4" -t 130 \
            -vf "scale=582:328:flags=lanczos,fps=$fps" -an -c:v libx264 -preset ultrafast -threads 2 \
            -crf 13 -pix_fmt yuv420p -g "$fps" -keyint_min "$fps" -sc_threshold 0 "$video"
        sha256sum "$video"
        device push "$video" /data/local/tmp/CompilationQA/
    done
    upgrade_check() {
        local log="$fixtures/upgrade-$1.log"
        device logcat -c
        device shell am instrument -w -r -e class com.example.compilationmaker.UpgradeContinuityTest \
            -e upgradePhase "$1" com.hughbechainez.compilationmaker.test/androidx.test.runner.AndroidJUnitRunner | tee "$log"
        device logcat -d -s DenseQA:I AndroidRuntime:E
        grep -Eq 'OK \(1 test\)' "$log"
    }
    device install -r -g "$previous"
    device install -r -g "$tests"
    upgrade_check seed
fi
device install -r -g "$apk"
device install -r -g "$tests"
if [[ ${GITHUB_ACTIONS:-} == true ]]; then
    upgrade_check check
    # Repeat the main suite from a fresh installation on the same disposable emulator.
    device uninstall com.hughbechainez.compilationmaker.test
    device uninstall com.hughbechainez.compilationmaker
    device install -g "$apk"
    device install -g "$tests"
fi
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
# A boot-complete property does not guarantee the launcher or window manager
# is ready. Restart the launcher and require actual window focus before Espresso.
package=com.hughbechainez.compilationmaker
launcher=com.android.launcher3
focus() { device shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' || true; }
wait_for_focus() {
    local expected=$1
    local state
    for ((i=0;i<45;i++)); do
        state=$(focus)
        if [[ "$state" != *"Application Not Responding"* &&
              "$state" == *"mCurrentFocus="* ]]; then
            if grep -F 'mCurrentFocus=' <<<"$state" | grep -Fq "$expected/"; then
                return 0
            fi
        fi
        sleep 1
    done
    focus >&2
    return 1
}
prepare_focus() {
    device shell input keyevent KEYCODE_WAKEUP
    device shell wm dismiss-keyguard
    device shell am force-stop "$launcher"
    device shell input keyevent KEYCODE_HOME
    wait_for_focus "$launcher" || return 1
    device shell am start -W -n "$package/com.example.compilationmaker.MainActivity"
    wait_for_focus "$package"
}
diagnostics() {
    focus
    device logcat -d -s AndroidRuntime:E ActivityTaskManager:I WM-WorkerWrapper:E | tail -100 || true
}
report=$(mktemp)
for attempt in 1 2; do
    if ! prepare_focus; then
        diagnostics
        if [[ "$attempt" == 1 ]]; then
            echo "Emulator focus preflight failed; restarting launcher once"
            continue
        fi
        exit 1
    fi
    device logcat -c
    # The instrumentation output, not merely adb's exit code, is the test gate.
    if device shell am instrument -w -r -e class com.example.compilationmaker.BatchScanRegressionTest \
        "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$report" &&
        grep -Eq 'OK \(6 tests\)' "$report"; then
        device logcat -d -s BatchScanQA:I
        # Verify the staged private clip without loosening the release FileProvider contract.
        device shell am instrument -w -r -e class com.example.compilationmaker.IntermediateCompilationVerificationTest \
            "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$report"
        grep -Eq 'OK \(1 test\)' "$report"
        # Signed release CI has ffmpeg and a disposable emulator. Exercise an exact
        # positive start, a second GOP-aligned join, and a deliberately unaligned cut.
        if [[ ${GITHUB_ACTIONS:-} == true ]]; then
            sample="$fixtures/synthetic-exact-gop60.mp4"
            ffmpeg -hide_banner -loglevel error -nostdin -y \
                -f lavfi -i testsrc2=s=582x328:r=60:d=12 \
                -f lavfi -i sine=frequency=700:sample_rate=48000:duration=12 \
                -c:v libx264 -preset ultrafast -threads 2 -pix_fmt yuv420p \
                -g 60 -keyint_min 60 -sc_threshold 0 -c:a aac -b:a 96k -movflags +faststart "$sample"
            sha256sum "$sample" "$fixtures/Batch_Match.mp4" "$fixtures/Batch_Empty.mp4" "$apk"
            device push "$sample" /data/local/tmp/CompilationQA/synthetic-exact-gop60.mp4
            device shell am instrument -w -r -e class com.example.compilationmaker.ExportTelemetryInstrumentationTest \
                "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$report"
            grep -Eq 'OK \(1 test\)' "$report"
        fi
        exit 0
    fi
    device logcat -d -s BatchScanQA:I
    state=$(focus)
    diagnostics
    # Retry only the observed infrastructure failure, never an app assertion.
    if [[ "$attempt" == 1 && "$state" == *"Application Not Responding: $launcher"* ]] &&
        grep -q 'RootViewWithoutFocusException' "$report" &&
        ! grep -Eq 'AssertionError|ComparisonFailure' "$report"; then
        echo "System launcher ANR stole focus; retrying the complete suite once"
        device shell pm clear "$package" >/dev/null
        device shell pm grant "$package" android.permission.READ_MEDIA_VIDEO
        device shell pm grant "$package" android.permission.POST_NOTIFICATIONS
    else
        exit 1
    fi
done
exit 1
