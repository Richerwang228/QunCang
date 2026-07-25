#!/bin/sh
set -eu

ROOT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
ADB=${ADB:-"$HOME/Library/Android/sdk/platform-tools/adb"}
APK="$ROOT_DIR/core-jobs/build/outputs/apk/androidTest/debug/core-jobs-debug-androidTest.apk"
PACKAGE="com.wangzexiang.quncang.jobs.test"
RUNNER="$PACKAGE/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS="com.wangzexiang.quncang.jobs.ForceStopRecoveryMarkerInstrumentedTest"

cd "$ROOT_DIR"
: "${JAVA_HOME:=/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export JAVA_HOME
./gradlew :core-jobs:assembleDebugAndroidTest
"$ADB" get-state >/dev/null
"$ADB" install -r -t "$APK" >/dev/null
trap '"$ADB" uninstall "$PACKAGE" >/dev/null 2>&1 || true' EXIT

"$ADB" shell am instrument -w -e forceStopPhase seed -e class "$TEST_CLASS#phaseOneSeedPersistentMarker" "$RUNNER"
"$ADB" shell am force-stop "$PACKAGE"
"$ADB" shell am instrument -w -e forceStopPhase verify -e class "$TEST_CLASS#phaseTwoVerifyMarkerAndRecovery" "$RUNNER"
