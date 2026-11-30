#!/usr/bin/env bash
# TEMPORARY: runs the shard the flaky insets test fails in, as CI does, and keeps its log.
set -uo pipefail
./gradlew :superwall:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.numShards=5 -Pandroid.testInstrumentationRunnerArguments.shardIndex=3 -x lint -x lintDebug -x lintVitalRelease
mkdir -p diag
find superwall/build/outputs/androidTest-results -name 'logcat-*PaywallActivityInsetsTest-navigationBarStrip*' -exec cp {} diag/ \;
find superwall/build/outputs/androidTest-results -name 'TEST-*.xml' -exec cp {} diag/ \;
exit 0
