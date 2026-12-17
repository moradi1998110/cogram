#!/usr/bin/env bash
# Installs the benchmark on the running emulator, runs it and prints its report; fails when a check failed. Then starts
# it again after a forced stop, after a new screen lock and after an update, where the app's key must be the same.
# The emulator shows whether the library works and the copied data is right. Its speed says nothing about a phone's.
set -euo pipefail

apk="$1"
out="$2"

# Runs a measurement over some messages and adds its report to the output; extra arguments say what came before it.
run() {
  local messages="$1" title="$2" report
  adb shell am force-stop app.phogram.dbbench
  adb logcat -c
  adb shell am start -W -n app.phogram.dbbench/.MainActivity --ei messages "$messages"
  for _ in $(seq 1 180); do
    sleep 5
    report=$(adb logcat -d -v raw -s dbbench)
    if grep -q '^RESULT' <<< "$report"; then break; fi
  done
  printf '=== %s\n%s\n' "$title" "$report" | tee -a "$out"
  if ! grep -q '^RESULT PASS' <<< "$report"; then
    adb logcat -d -b crash | tail -50
    exit 1
  fi
}

# Runs again and requires the key of the first run.
run_again() {
  run 2000 "$1"
  grep -q '^lasting key: the same' <<< "$(tail -n +"$(grep -n "^=== $1" "$out" | cut -d: -f1)" "$out")"
}

: > "$out"
adb install -r "$apk"
run 20000 "first start"
run_again "after a forced stop"
adb install -r "$apk"
run_again "after an update"
# Android 7 has no command for it.
if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -ge 28 ]; then
  adb shell locksettings set-pin 1234
  run_again "with a screen lock"
  adb shell locksettings clear --old 1234
  run_again "without the screen lock"
fi
