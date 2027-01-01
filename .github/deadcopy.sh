#!/usr/bin/env bash
# 0.2.49 (owner-approved audit item, upstream NewBlackBox PR #75 "Recover from dead clone
# processes and stale tasks"): a copy whose process died while its task stayed in Recents must
# open again (no black / empty screen). Steps, per round:
#   1. open the copy (Hamzad's launch path, SmokeActivity = «اجرا»), wait for TARGET_STARTED
#   2. HOME (the copy's task stays in Recents), kill -9 the copy's process
#   3. open the copy again from Hamzad: the engine finds the copy's old task (still in Recents) and
#      moves it to the front, as a tap in Recents does -> a new TARGET_STARTED with a new pid
#   (done twice). A Recents tap itself is not simulated (no shell command for it).
# Result lines in deadcopy-out/result.txt; exit 0 = PASS (used as a smoke gate too).
set -u
OUT=${DEADCOPY_OUT:-deadcopy-out}; mkdir -p $OUT
HOST=com.tiralta.hamzad
CLS=com.velora.multiclone
PKG=${PKG_OVERRIDE:-com.velora.mcsmoke}
RESULT=0
res() { echo "$*" | tee -a $OUT/result.txt; }
if [ "${DEADCOPY_STANDALONE:-1}" = 1 ]; then
  adb wait-for-device
  adb logcat -G 16M >/dev/null 2>&1 || true
  timeout 240 adb install -r -g apks/host.apk | tail -1
  timeout 240 adb install -r -g apks/probe.apk | tail -1
  timeout 20 adb shell pm grant $HOST android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
fi
SDK=$(timeout 20 adb shell getprop ro.build.version.sdk | tr -d '\r')
started_pid() { timeout 30 adb logcat -d -s MCSMOKE:I | grep "TARGET_STARTED" | tail -1 | grep -oE " pid=[0-9]+" | cut -d= -f2; }
wait_started() { # wait_started <seconds>
  local n=$(( $1 / 3 ))
  for i in $(seq 1 $n); do sleep 3; p=$(started_pid); [ -n "$p" ] && { echo "$p"; return 0; }; done
  return 1
}
alive() { [ -n "$1" ] && [ "$(timeout 20 adb shell "[ -d /proc/$1 ] && echo y || echo n" | tr -d '\r')" = y ]; }
focus() { timeout 20 adb shell dumpsys window 2>/dev/null | grep -m1 -E "mCurrentFocus" | tr -d '\r' | sed 's/^ *//'; }
recents() { timeout 30 adb shell dumpsys activity recents 2>/dev/null | grep -E "Recent #|realActivity|affinity=top.niunaijun" | grep -B1 -A1 "$HOST" | tr -d '\r' | head -12; }
# A unique -d per start: without it the 2nd start only brought Hamzad's old SmokeActivity task to the
# front (ActivityTaskManager "result code=2" = START_TASK_TO_FRONT, the same intent as the task's base
# intent), SmokeActivity never ran and the engine was never asked (probe run 53179799980, API 33/35/37).
LAUNCH_N=0
launch() { LAUNCH_N=$((LAUNCH_N + 1)); timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity -d "hzdeadcopy://start/$LAUNCH_N/$(date +%s)" --es pkg $PKG "$@" >/dev/null 2>&1; }
killpid() { timeout 20 adb shell su 0 kill -9 $1 >/dev/null 2>&1 || timeout 20 adb shell run-as $HOST kill -9 $1 >/dev/null 2>&1; sleep 2; ! alive $1; }

# 1. first start (creates the copy when there is none)
adb logcat -c
launch $( [ "${DEADCOPY_STANDALONE:-1}" = 1 ] && echo "--ez add true" )
P1=$(wait_started 150)
if [ -z "$P1" ]; then res "deadcopy FAIL: the copy never started (API $SDK)"; exit 1; fi
res "deadcopy (info) API $SDK first start pid=$P1 focus=[$(focus)]"

round() { # round <name>
  local name=$1 p0=$2
  timeout 20 adb shell input keyevent KEYCODE_HOME; sleep 4
  echo "---- recents before the kill ($name)" >> $OUT/$name-recents.txt; recents >> $OUT/$name-recents.txt
  if ! killpid $p0; then res "deadcopy FAIL ($name): could not kill the copy pid $p0"; RESULT=1; return 1; fi
  sleep 3
  echo "---- recents after the kill ($name)" >> $OUT/$name-recents.txt; recents >> $OUT/$name-recents.txt
  res "deadcopy (info) $name: killed copy pid $p0; task still in recents: $(grep -c "$HOST" $OUT/$name-recents.txt)"
  adb logcat -c
  launch
  local p
  p=$(wait_started 60)
  sleep 3
  timeout 90 adb logcat -d -v threadtime > $OUT/$name-logcat.txt
  timeout 30 adb exec-out screencap -p > $OUT/$name-screen.png 2>/dev/null || true
  local f; f=$(focus)
  local eng; eng=$(grep -oE "MultiCloneLaunch.*engine (start|task)[^$]*" $OUT/$name-logcat.txt | sed 's/^MultiCloneLaunch *: *//' | head -3 | tr '\n' '|')
  local dead; dead=$(grep -cE "dead (task|process record)|stale process record" $OUT/$name-logcat.txt)
  if [ -n "$p" ] && [ "$p" != "$p0" ] && alive "$p"; then
    res "deadcopy $name PASS: reopened pid=$p focus=[$f] engine=[$eng] dead-notes=$dead"
    LASTPID=$p
  else
    res "deadcopy $name FAIL: no new start within 60 s (pid=${p:-none}) focus=[$f] engine=[$eng] dead-notes=$dead"
    RESULT=1; LASTPID=""
    grep -E "MultiCloneLaunch|ProxyActivity|HCallback|FATAL|ActivityTaskManager.*$HOST" $OUT/$name-logcat.txt | head -40
  fi
}
LASTPID=$P1
round launch $P1
[ -n "$LASTPID" ] && round launch2 $LASTPID
timeout 20 adb shell input keyevent KEYCODE_HOME
echo "======== deadcopy (API $SDK)"; cat $OUT/result.txt
exit $RESULT
