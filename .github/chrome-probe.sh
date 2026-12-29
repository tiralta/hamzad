#!/usr/bin/env bash
# 0.2.34 (owner 2026-12-30): Chrome running INSIDE a copy does not open google.com (no sign-in, no
# Drive). Diagnostic only, never a gate: Google Play emulator image, the phone's own Chrome first
# (baseline), then a copy of Chrome. Each opens https://www.google.com and https://example.com;
# the page text (uiautomator), a screenshot and the logcat are kept for every load.
#   result.txt : native/copy x google/example -> LOADED / ERROR(<net error>) / UNKNOWN
set -u
OUT=chrome-out; mkdir -p $OUT
HOST=com.velora.multiclone
CH=com.android.chrome
res() { echo "$*" | tee -a $OUT/result.txt; }
shot() { timeout 30 adb shell screencap -p /sdcard/shot.png >/dev/null 2>&1 && timeout 30 adb pull /sdcard/shot.png "$1" >/dev/null 2>&1 || true; }
dump() { timeout 40 adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; timeout 30 adb pull /sdcard/ui.xml "$1" >/dev/null 2>&1 || : > "$1"; }
adb wait-for-device
adb logcat -G 16M || true
adb shell getprop ro.build.version.sdk | tee $OUT/sdk.txt
P=$(timeout 30 adb shell pm path $CH | tr -d '\r'); echo "$P" > $OUT/chrome-path.txt
timeout 60 adb shell dumpsys package $CH | grep -m3 -E "versionName|versionCode|sharedLibr" | tee $OUT/chrome-version.txt
timeout 60 adb shell dumpsys webviewupdate | head -20 > $OUT/webview.txt
timeout 30 adb shell settings get global private_dns_mode > $OUT/private-dns.txt
if [ -z "$P" ]; then res "Chrome not on this image"; exit 0; fi
timeout 240 adb install -r -g apks/host.apk | tee $OUT/install.txt

# Taps through Chrome's first-run screens (whatever process shows them).
fre() {
  for i in $(seq 1 10); do
    dump $OUT/fre.xml
    hit=""
    for t in "Use without an account" "Accept &amp; continue" "Accept & continue" "Continue as guest" "No thanks" "No, thanks" "Got it" "Skip" "Not now" "Continue" "Allow"; do
      b=$(grep -oE "text=\"$t\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" $OUT/fre.xml | head -1 | grep -oE "\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]")
      if [ -n "$b" ]; then hit="$t $b"; break; fi
    done
    [ -z "$hit" ] && return 0
    set -- $(echo "$b" | tr '[],' '   ')
    x=$(( ($1 + $3) / 2 )); y=$(( ($2 + $4) / 2 ))
    echo "fre tap: $hit -> $x,$y" | tee -a $OUT/fre-taps.txt
    timeout 20 adb shell input tap $x $y; sleep 4
  done
}

verdict() { # verdict <ui.xml>
  if grep -q 'package="com.google.android.apps.nexuslauncher"' "$1" && ! grep -qE 'package="com.android.chrome"|package="com.velora.multiclone"' "$1"; then echo "NOT_SHOWN(launcher in front)"
  elif [ ! -s "$1" ]; then echo "NO_UI_DUMP"
  elif grep -qoE "ERR_[A-Z_]+" "$1"; then echo "ERROR($(grep -oE 'ERR_[A-Z_]+' "$1" | head -1))"
  elif grep -qiE "can.t be reached|No internet|isn.t working|took too long" "$1"; then echo "ERROR(text)"
  elif grep -qiE "Example Domain|Google Search|I.m Feeling Lucky|Search Google|Before you continue|google.com" "$1"; then echo "LOADED"
  else echo "UNKNOWN"; fi
}

load() { # load <who> <name> <url>
  local who=$1 name=$2 url=$3
  adb logcat -c
  if [ "$who" = native ]; then
    timeout 30 adb shell am start -a android.intent.action.VIEW -d "$url" -p $CH >/dev/null 2>&1
  else
    timeout 30 adb shell am start -n $HOST/.SmokeActivity --es pkg $CH --es url "$url" >/dev/null 2>&1
  fi
  sleep 6; fre; sleep 20
  dump $OUT/$who-$name.xml; shot $OUT/$who-$name.png
  timeout 90 adb logcat -d -v threadtime > $OUT/$who-$name-logcat.txt
  grep "MCSMOKE" $OUT/$who-$name-logcat.txt | sed 's/^.*MCSMOKE *: //' >> $OUT/mcsmoke.txt
  res "$who $name $(verdict $OUT/$who-$name.xml)"
  grep -hoE "net::ERR_[A-Z_]+|ERR_[A-Z_]+" $OUT/$who-$name-logcat.txt | sort | uniq -c > $OUT/$who-$name-neterrors.txt
}

# ---- native Chrome (baseline: the emulator's own network)
timeout 30 adb shell am start -a android.intent.action.VIEW -d https://www.google.com -p $CH >/dev/null 2>&1
sleep 8; fre
load native google https://www.google.com
load native example https://example.com
timeout 30 adb shell am force-stop $CH

# ---- Chrome in a copy
adb logcat -c
timeout 30 adb shell am start -n $HOST/.SmokeActivity --es pkg $CH >/dev/null 2>&1
for i in $(seq 1 30); do sleep 5; timeout 30 adb logcat -d -s MCSMOKE:I | grep -q "LAUNCH result" && break; done
timeout 90 adb logcat -d -v threadtime > $OUT/copy-launch-logcat.txt
grep "MCSMOKE" $OUT/copy-launch-logcat.txt | sed 's/^.*MCSMOKE *: //' | tee -a $OUT/mcsmoke.txt
res "copy launch: $(grep -oE 'LAUNCH result=[a-z]+' $OUT/copy-launch-logcat.txt | tail -1)"
sleep 10; fre; shot $OUT/copy-first.png; dump $OUT/copy-first.xml
load copy google https://www.google.com
load copy example https://example.com
load copy google2 https://www.google.com
timeout 30 adb shell dumpsys activity processes $HOST > $OUT/host-processes.txt 2>&1
timeout 30 adb shell ps -A -o PID,UID,NAME > $OUT/ps.txt 2>&1
timeout 60 adb shell dumpsys activity exit-info $HOST > $OUT/exit-info.txt 2>&1
grep -hE "Fatal signal|F DEBUG   : (pid|signal|Abort|    #0[0-3])" $OUT/*-logcat.txt | sort -u > $OUT/native-crashes.txt
res "native crashes seen: $(grep -c 'Fatal signal' $OUT/native-crashes.txt)"
res "done"
