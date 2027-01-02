#!/bin/bash
# Opens and closes screens of the demo chats on the emulator, then tells what keeps the closed ones in memory.
# The heap dumps stay on the runner: only the chains of class names, the steps and the pictures are kept.
# Needs the debug build, whose memory the shell may dump, and the 320x640 screen for the chat taps.
PACKAGE=${SMOKE_PACKAGE:-app.phogram.test}
START="$PACKAGE/org.telegram.messenger.DefaultIcon"
OUT=smoke
DUMPS=$(mktemp -d)
mkdir -p "$OUT"

step() { echo "$(date +%T) $*" | tee -a "$OUT/steps.txt"; }

shows() {
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 || true
  adb exec-out cat /sdcard/ui.xml | grep -q "$1"
}

picture() { adb exec-out screencap -p > "$OUT/$1.png" || true; }

start_app() {
  adb shell am start -W -n "$START" > /dev/null
  sleep 6
}

# Opens the chat on the given row and says whether it opened: a run that opened none proves nothing.
open_chat() {
  adb shell input tap 160 "$1"
  sleep 4
  if shows 'content-desc="Chats"\|text="Chats"'; then step "chat at $1: NOT opened"; else step "chat at $1: opened"; fi
}

back() {
  adb shell input keyevent 4
  sleep 3
}

# The dump collects the memory first (-g). It is written by the app, so its size is watched until it settles.
dump() {
  local file="/data/local/tmp/$1.hprof" size=-1 now
  # What the last closing left running ends, and the caches of screens just closed are let go of.
  sleep 15
  adb shell am dumpheap -g "$PACKAGE" "$file"
  for _ in $(seq 1 60); do
    sleep 3
    now=$(adb shell stat -c %s "$file" 2> /dev/null | tr -d '\r')
    [ -n "$now" ] && [ "$now" -gt 0 ] && [ "$now" = "$size" ] && break
    size=$now
  done
  adb pull "$file" "$DUMPS/$1.hprof" > /dev/null
  adb shell rm -f "$file"
  step "dump $1: $size bytes"
  timeout 900 python3 .github/scripts/heap-holders.py "$DUMPS/$1.hprof" > "$OUT/holders-$1.txt" 2>&1 || step "dump $1: not read"
  rm -f "$DUMPS/$1.hprof"
  echo "######## $1"
  head -c 30000 "$OUT/holders-$1.txt"
}

adb install -r -t -g dist/cogram-x86_64-debug.apk
adb shell am start -n "$START"
sleep 30
adb shell am force-stop "$PACKAGE"

# The demo backend serves chats without a server; its switch is a preference, as in smoke.sh.
echo '<?xml version="1.0" encoding="utf-8"?><map><boolean name="demo" value="true" /></map>' > "$DUMPS/demo.xml"
adb push "$DUMPS/demo.xml" /data/local/tmp/demo.xml > /dev/null
adb shell chmod 644 /data/local/tmp/demo.xml
adb shell run-as "$PACKAGE" mkdir -p shared_prefs
adb shell run-as "$PACKAGE" cp /data/local/tmp/demo.xml shared_prefs/cogram_gateway.xml
adb shell am start -n "$START"
sleep 45
picture 1-chats

# Chats opened and closed, nothing else done in them.
for row in 160 230 160 230; do
  open_chat "$row"
  [ "$row" = 230 ] && picture 2-chat
  back
done
dump 1-chats

# The same with a message written and sent, which opens the keyboard.
for _ in 1 2 3; do
  open_chat 160
  adb shell input tap 120 600
  sleep 2
  adb shell input text hello
  sleep 1
  adb shell input keycombination 113 66
  sleep 4
  picture 3-typed
  # The first closes the keyboard.
  back
  shows 'text="Chats"' || back
done
dump 2-typed

# The app left with Back, which closes the main page, and opened again with a chat each time.
for _ in 1 2 3; do
  shows 'text="Chats"' && back
  start_app
  open_chat 160
  back
done
picture 4-again
dump 3-left

# The page made again by the system while a chat is open, as on a phone short of memory.
adb shell settings put global always_finish_activities 1
for _ in 1 2 3; do
  open_chat 160
  adb shell input keyevent 3
  sleep 4
  start_app
  shows 'text="Chats"' || back
done
adb shell settings put global always_finish_activities 0
picture 5-remade
dump 4-remade

# The map opened in its tab, and the app left with Back and opened again each time.
for _ in 1 2 3; do
  shows 'text="Chats"' || start_app
  adb shell input tap 224 612
  sleep 10
  picture 6-maps
  adb shell input tap 32 612
  sleep 2
  back
  start_app
done
dump 5-maps

# The page made again by the system with the map open: the app leaves a change of the font's size to it.
adb logcat -b events -c
for scale in 1.15 1.0 1.15; do
  adb shell input tap 224 612
  sleep 10
  adb shell settings put system font_scale "$scale"
  sleep 10
done
step "made again with the map open: $(adb logcat -d -b events | grep -c "wm_relaunch.*$PACKAGE") of 3"
picture 7-maps-remade
dump 6-maps-remade
adb logcat -d -b crash > "$OUT/crash.txt" || true
