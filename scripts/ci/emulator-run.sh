#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Runs inside the emulator started by reactivecircus/android-emulator-runner (see
# .github/workflows/emulator.yml). MODE: tests | screenshots | both (default tests).
#
#   tests        :ui:connectedDebugAndroidTest (instrumented smoke tests)
#   screenshots  install the debug APK, start the app from the launcher and save a real screenshot
#                of the launch flow (login screen with the mock API) to $SHOT_DIR (default
#                build/screenshots)
#
# Uses only adb; no extra dependencies.
set -euo pipefail

MODE="${MODE:-tests}"
PKG="${APP_PACKAGE:-io.routedns.awg.debug}"
LAUNCH_ACTIVITY="org.amnezia.awg.launch.LaunchActivity"
OUT="${SHOT_DIR:-build/screenshots}"
API="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
# -ProutevpnApiBaseUrl= (empty) builds the app against the in-app mock API, so the tests and
# screenshots do not depend on the real RouteVPN API being up.
GRADLE_FLAGS=(--no-daemon --stacktrace --max-workers=2 -Dorg.gradle.parallel=false -ProutevpnApiBaseUrl=)

run_tests() {
  ./gradlew "${GRADLE_FLAGS[@]}" :ui:connectedDebugAndroidTest
}

shot() {  # shot <name>
  local file="${OUT}/api${API}-$1.png"
  adb exec-out screencap -p > "${file}"
  [[ "$(stat -c %s "${file}")" -gt 2000 ]] || { echo "::error::screenshot ${file} is empty"; return 1; }
  echo "saved ${file} ($(stat -c %s "${file}") bytes)"
}

take_screenshots() {
  mkdir -p "${OUT}"
  ./gradlew "${GRADLE_FLAGS[@]}" :ui:installDebug
  adb shell pm clear "${PKG}" >/dev/null 2>&1 || true   # fresh state: signed out, no tunnels
  adb shell input keyevent KEYCODE_HOME
  # The launcher entry: signed out, so it opens the login screen (debug build, mock API).
  adb shell am start -W -n "${PKG}/${LAUNCH_ACTIVITY}" >/dev/null
  sleep 6
  shot 01-login
  {
    echo "device: API ${API}, $(adb shell getprop ro.product.model | tr -d '\r')"
    echo "screen: $(adb shell wm size | tr -d '\r')"
    echo "app: ${PKG}"
  } > "${OUT}/device.txt"
}

case "${MODE}" in
  tests)       run_tests ;;
  screenshots) take_screenshots ;;
  both)        take_screenshots; run_tests ;;
  *) echo "::error::unknown MODE ${MODE}"; exit 1 ;;
esac
