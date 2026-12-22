#!/usr/bin/env bash
set -euo pipefail
adb shell wm size 1080x2400
adb shell wm density 420
adb shell settings put secure show_ime_with_hard_keyboard 0
adb install -r -t androidApp/build/outputs/apk/standard/release/*.apk
adb install -r -t androidApp/build/outputs/apk/androidTest/standard/release/*.apk
package=com.unitrading.demo.credentialtest
adb shell pm grant "$package" android.permission.POST_NOTIFICATIONS
adb logcat -b crash -c
trap 'adb logcat -b crash -d' EXIT
failed=0
for test in firstLaunchStaysOnActivationScreen freshActivationEntersLoginAndRestoresOnRelaunch restoredActivationOpensBrokerLogin releaseChartSurvivesLoginReturnAndRecreation; do
  echo "Running $test"
  adb shell am force-stop "$package"
  adb shell am instrument -w -e class "com.unitrading.android.AppearanceUiTest#$test" "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee /tmp/phone-result.txt
  if ! grep -Fq 'OK (1 test)' /tmp/phone-result.txt; then
    echo "FAIL: $test"
    failed=1
    continue
  fi
  echo "PASS: $test"
done
adb logcat -b crash -d > /tmp/phone-crash.txt
if grep -Fq "$package" /tmp/phone-crash.txt; then exit 1; fi
[ "$failed" = 0 ]
echo "PASS: no app crash in Android crash buffer"
