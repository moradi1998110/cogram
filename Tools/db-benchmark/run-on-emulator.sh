#!/usr/bin/env bash
# Installs the benchmark on the running emulator, runs it and prints its report; fails when a check failed.
# The emulator shows whether the library works and the copied data is right. Its speed says nothing about a phone's.
set -euo pipefail

apk="$1"
out="$2"

adb install -r "$apk"
adb logcat -c
adb shell am start -W -n app.phogram.dbbench/.MainActivity --ei messages 20000
for _ in $(seq 1 180); do
  sleep 5
  adb logcat -d -v raw -s dbbench > "$out"
  if grep -q '^RESULT' "$out"; then break; fi
done
cat "$out"
if ! grep -q '^RESULT PASS' "$out"; then
  adb logcat -d -b crash | tail -50
  exit 1
fi
