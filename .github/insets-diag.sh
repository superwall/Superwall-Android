#!/usr/bin/env bash
# TEMPORARY: runs the flaky insets test a few times and keeps what it saw.
set -uo pipefail
./gradlew :superwall:assembleDebugAndroidTest -x lint -q
apk=$(find superwall/build/outputs/apk/androidTest -name '*.apk' | head -n 1)
adb install -r -t "$apk"
mkdir -p diag
for i in 1 2 3 4; do
  adb logcat -c
  adb shell am instrument -w -e class com.superwall.sdk.paywall.view.PaywallActivityInsetsTest#navigationBarStripFollowsInterfaceStyleOverride com.superwall.sdk.test/androidx.test.runner.AndroidJUnitRunner | tee "diag/run-$i.txt"
  adb logcat -d -s InsetsDiag:I | tee "diag/samples-$i.txt"
  adb logcat -d > "diag/logcat-$i.txt"
done
adb pull /sdcard/Android/data/com.superwall.sdk.test/files diag/files || true
exit 0
