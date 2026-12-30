#!/usr/bin/env bash
# 0.2.34 (owner 2026-12-30): Chrome running INSIDE a copy does not open google.com (no sign-in, no
# Drive). Diagnostic only, never a gate: Google Play emulator image, the phone's own Chrome first
# (baseline), then a copy of Chrome. Each opens https://www.google.com and https://example.com;
# the page text (uiautomator), a screenshot and the logcat are kept for every load.
#   result.txt : native/copy x google/example -> LOADED / ERROR(<net error>) / UNKNOWN
set -u
OUT=chrome-out; mkdir -p $OUT
HOST=com.tiralta.hamzad      # applicationId since 0.2.37
CLS=com.velora.multiclone    # namespace: activity/service classes keep this name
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

# Taps through Chrome's first-run screens and "isn't responding" dialogs (whatever process shows
# them). The same button tapped 4 times in a row means the screen is stuck: stop and report it.
fre() {
  local last="" same=0
  for i in $(seq 1 14); do
    dump $OUT/fre.xml
    hit=""
    for t in "Stay signed out" "Use without an account" "No thanks" "No, thanks" "Skip" "Accept &amp; continue" "Accept & continue" "Continue as guest" "Got it" "Not now" "Wait" "Continue" "Allow" "OK"; do
      b=$(grep -oE "text=\"$t\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" $OUT/fre.xml | head -1 | grep -oE "\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]")
      if [ -n "$b" ]; then hit="$t $b"; break; fi
    done
    [ -z "$hit" ] && return 0
    if [ "$hit" = "$last" ]; then same=$((same+1)); else same=0; fi
    last="$hit"
    if [ $same -ge 4 ]; then echo "fre STUCK on: $hit" | tee -a $OUT/fre-taps.txt; shot $OUT/fre-stuck-$(date +%s).png; return 1; fi
    set -- $(echo "$b" | tr '[],' '   ')
    x=$(( ($1 + $3) / 2 )); y=$(( ($2 + $4) / 2 ))
    echo "fre tap: $hit -> $x,$y" | tee -a $OUT/fre-taps.txt
    timeout 20 adb shell input tap $x $y; sleep $([ $same -gt 0 ] && echo 10 || echo 4)
  done
}

urlbar() { grep -oE 'resource-id="com.android.chrome:id/url_bar"' "$1" >/dev/null && grep -oE 'text="[^"]*" resource-id="com.android.chrome:id/url_bar"' "$1" | head -1 | sed -E 's/^text="([^"]*)".*/\1/'; }
verdict() { # verdict <ui.xml> <name>
  local u; u=$(urlbar "$1")
  if grep -q 'package="com.google.android.apps.nexuslauncher"' "$1" && ! grep -qE 'package="com.android.chrome"|package="com.tiralta.hamzad"' "$1"; then echo "NOT_SHOWN(launcher in front)"
  elif [ ! -s "$1" ]; then echo "NO_UI_DUMP"
  elif grep -q "isn't responding" "$1"; then echo "ANR_DIALOG"
  elif grep -q 'signin_fre\|fre_pager' "$1"; then echo "FIRST_RUN_SCREEN"
  elif grep -qoE "ERR_[A-Z_]+" "$1"; then echo "ERROR($(grep -oE 'ERR_[A-Z_]+' "$1" | head -1)) url=[$u]"
  elif grep -qiE "can.t be reached|No internet|isn.t working|took too long|Aw, Snap|went wrong" "$1"; then echo "ERROR(text) url=[$u]"
  elif [ "$2" = example ] && grep -q "Example Domain" "$1"; then echo "LOADED url=[$u]"
  elif [ "$2" = google2 ] && echo "$u" | grep -qiE "hamzad|google" && grep -qiE 'text="(All|Images|Videos|News|Sign in|Tools|Our systems have detected unusual traffic[^"]*|About this page)"|content-desc="(Google|Search|Images|All)"' "$1"; then echo "LOADED url=[$u]"
  elif [ "$2" != example ] && echo "$u" | grep -q "google" && grep -qiE 'text="(Google Search|I.m Feeling Lucky|Sign in|Images|Gmail|Before you continue[^"]*|Accept all|Reject all)"|content-desc="(Google|Search|Google Search)"' "$1"; then echo "LOADED url=[$u]"
  elif [ -n "$u" ]; then echo "URL_ONLY(no page content seen) url=[$u]"
  else echo "UNKNOWN"; fi
}

load() { # load <who> <name> <url> : up to ~3 min of tries until the page shows
  local who=$1 name=$2 url=$3 v=""
  adb logcat -c
  for try in 1 2 3 4 5 6; do
    if [ "$who" = native ]; then
      timeout 30 adb shell am start -a android.intent.action.VIEW -d "$url" -p $CH >/dev/null 2>&1
    else
      timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH --es url "$url" >/dev/null 2>&1
    fi
    sleep 8; fre; sleep 15
    dump $OUT/$who-$name.xml; shot $OUT/$who-$name.png
    v=$(verdict $OUT/$who-$name.xml $name)
    echo "$who $name try $try: $v" | tee -a $OUT/tries.txt
    case "$v" in LOADED*) break;; esac
  done
  timeout 90 adb logcat -d -v threadtime > $OUT/$who-$name-logcat.txt
  grep "MCSMOKE" $OUT/$who-$name-logcat.txt | sed 's/^.*MCSMOKE *: //' >> $OUT/mcsmoke.txt
  res "$who $name $v"
  grep -hoE "net::ERR_[A-Z_]+|ERR_[A-Z_]+" $OUT/$who-$name-logcat.txt | sort | uniq -c > $OUT/$who-$name-neterrors.txt
  grep -hE "MultiCloneBind REFUSED|MultiCloneProc init .*failed|Exiting child process|onServiceDisconnected|ChildProcessConn|has died: .*$HOST|exited cleanly|ANR in" $OUT/$who-$name-logcat.txt | cut -c1-300 > $OUT/$who-$name-children.txt
}

# ---- 0.2.40 uidgc: a copy of the probe calls Binder.getCallingUid() on 6 threads while another
# forces garbage collections (UidGcProbe), 25 s. Phone reports #65-#67: copies died in the GC's
# stack walk (GetOatMethodQuickCode) under the engine's getCallingUid hook.
uidgc() { # uidgc <tag>
  local id=$RANDOM$RANDOM
  timeout 120 adb install -r -g apks/probe.apk >/dev/null 2>&1 || true
  adb logcat -c
  timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg com.velora.mcsmoke --ez uidgc true --es uidgcmark $id >/dev/null 2>&1
  for i in $(seq 1 30); do sleep 4; timeout 30 adb logcat -d -s MCSMOKE:I | grep -q "UIDGC_DONE $id" && break; done
  sleep 3
  timeout 90 adb logcat -d -v threadtime > $OUT/uidgc-$1-logcat.txt
  local st dn fs
  st=$(grep -oE "UIDGC_START $id.*" $OUT/uidgc-$1-logcat.txt | head -1)
  dn=$(grep -oE "UIDGC_DONE $id.*" $OUT/uidgc-$1-logcat.txt | head -1)
  fs=$(grep -cE "Fatal signal|Check failed|GetOatMethodQuickCode" $OUT/uidgc-$1-logcat.txt)
  grep -E "Fatal signal|Abort message|GetOatMethodQuickCode|Check failed| #0[0-9] pc" $OUT/uidgc-$1-logcat.txt | head -30 > $OUT/uidgc-$1-crash.txt
  if [ -n "$dn" ] && [ "$fs" = 0 ]; then res "uidgc $1 PASS ${dn}"; else res "uidgc $1 FAIL start=[${st:-none}] done=[${dn:-none}] crash-lines=$fs"; fi
  timeout 30 adb shell am force-stop $HOST; sleep 2
}
uidgc first
uidgc second

# ---- native Chrome (baseline: the emulator's own network)
timeout 30 adb shell am start -a android.intent.action.VIEW -d https://www.google.com -p $CH >/dev/null 2>&1
sleep 8; fre
load native google https://www.google.com
load native example https://example.com
load native google2 "https://www.google.com/search?q=hamzad"
timeout 30 adb shell am force-stop $CH

# ---- Chrome in a copy
adb logcat -c
timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH >/dev/null 2>&1
for i in $(seq 1 30); do sleep 5; timeout 30 adb logcat -d -s MCSMOKE:I | grep -q "LAUNCH result" && break; done
timeout 90 adb logcat -d -v threadtime > $OUT/copy-launch-logcat.txt
grep "MCSMOKE" $OUT/copy-launch-logcat.txt | sed 's/^.*MCSMOKE *: //' | tee -a $OUT/mcsmoke.txt
res "copy launch: $(grep -oE 'LAUNCH result=[a-z]+' $OUT/copy-launch-logcat.txt | tail -1)"
sleep 10; fre; sleep 20; fre; shot $OUT/copy-first.png; dump $OUT/copy-first.xml
load copy google https://www.google.com
load copy example https://example.com
load copy google2 "https://www.google.com/search?q=hamzad"
# ---- 0.2.40 stay alive: the copy's Chrome stays open ~3 min, loading pages in between; its main
# process must keep the same pid, no native crash, and the last page must show (copy-alive.png).
HUID=$(timeout 30 adb shell pm list packages -U $HOST | tr -d '\r' | grep -m1 -oE "uid:[0-9]+" | cut -d: -f2)
echo "host uid: $HUID" | tee -a $OUT/alive.txt
chpids() { timeout 30 adb shell ps -A -o PID,UID,NAME 2>/dev/null | tr -d '\r' | awk -v u="$HUID" '$2==u && $3=="com.android.chrome" {print $1}' | sort | tr '\n' ' '; }
adb logcat -c
P0=$(chpids); echo "chrome main pid(s) in the copy at start: [$P0]" | tee -a $OUT/alive.txt
ALIVE_V=""
for step in 1 2 3 4 5 6; do
  case $step in
    2) timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH --es url https://example.com >/dev/null 2>&1 ;;
    4) timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH --es url "https://www.google.com/search?q=tiralta+hamzad" >/dev/null 2>&1 ;;
    6) timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH --es url https://example.com >/dev/null 2>&1 ;;
  esac
  sleep 30; fre
  echo "t=$((step*30))s pids=[$(chpids)]" | tee -a $OUT/alive.txt
done
for try in 1 2 3; do
  dump $OUT/copy-alive.xml; shot $OUT/copy-alive.png
  ALIVE_V=$(verdict $OUT/copy-alive.xml example)
  case "$ALIVE_V" in LOADED*) break;; esac
  timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $CH --es url https://example.com >/dev/null 2>&1; sleep 20; fre
done
P1=$(chpids)
timeout 90 adb logcat -d -v threadtime > $OUT/alive-logcat.txt
AC=$(grep -cE "Fatal signal" $OUT/alive-logcat.txt)
SAME=no; [ -n "$P0" ] && [ "$P0" = "$P1" ] && SAME=yes
if [ "$SAME" = yes ] && [ "$AC" = 0 ] && echo "$ALIVE_V" | grep -q LOADED; then res "copy alive PASS pid=[$P1] 180s, 3 loads, page $ALIVE_V"
else res "copy alive FAIL start=[$P0] end=[$P1] native-crashes=$AC page=$ALIVE_V"; fi
timeout 30 adb shell dumpsys activity processes $HOST > $OUT/host-processes.txt 2>&1
timeout 30 adb shell ps -A -o PID,UID,NAME > $OUT/ps.txt 2>&1
timeout 60 adb shell dumpsys activity exit-info $HOST > $OUT/exit-info.txt 2>&1
grep -hE "Fatal signal|F DEBUG   : (pid|signal|Abort|    #0[0-3])" $OUT/*-logcat.txt | sort -u > $OUT/native-crashes.txt
res "native crashes seen: $(grep -c 'Fatal signal' $OUT/native-crashes.txt)"
res "done"
