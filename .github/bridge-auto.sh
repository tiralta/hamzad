#!/usr/bin/env bash
# bridge 0.2.36e (owner 1 Jan 2027: «فعالش کن نسخه قدیمی پشتیبانی کنم همه رو خودش ذخیره کن بعد توی نسخه
# جدید بازیابی کنم»): «پشتیبان‌گیری الان» in the old app turns «ضبط کلید» on by itself for every copy with
# keys in the phone's chip, opens each one a few seconds (one at a time), stops it, then writes the backup.
# A copy that does nothing with its chip key (signed out) pauses the run until the owner signs in.
# apks/host-bridge.apk = this branch (com.velora.multiclone vc43)
# apks/host-new45.apk  = Tiralta Hamzad 0.2.45 (vc48, NEW45REF: answers recorded chip operations)
# apks/probe.apk       = smoke probe (NEW45REF, HwTokenProbe: session token under AES-GCM key mcsmoke_hwleg)
# Cases:
#   P  slot 0 keeps its session under the SHARED pre-0.2.9 chip key, slot 1 under its OWN chip key
#      (hamzad:1:<pkg>:mcsmoke_hwleg), slot 2 has an own chip key but is "signed out" (the probe never
#      touches a key); «ضبط کلید» is off everywhere                                              (gate)
#   A  the «پشتیبان‌گیری الان» handler only: the run lists 3 copies, records slots 0 and 1 by
#      itself, one copy open at a time (each stopped before the next opens)                      (gate)
#   S  slot 2: the run pauses on «این نسخه خارج شده…» with Hamzad's screen in front; the owner
#      (simulated) opens it with «باز کردن نسخه», signs in, taps «ادامه»; the run records it     (gate)
#   D  the run ends with the backup written: 3 copies, all hw=true with recorded operations     (gate)
#   R  Tiralta Hamzad 0.2.45 restores the file: all 3 copies open signed in with their own
#      sessions, the value re-encrypted last in the old app reads, no key generation            (gate)
set -u
OUT=smoke-out; mkdir -p $OUT
. "$(dirname "$0")/adb-retry.sh"
export ADB_RETRY_LOG=$OUT/adb-retries.txt; : > $ADB_RETRY_LOG
adb_retry_install "${RUNNER_TEMP:-/tmp}/adb-retry-bin"
PKG=com.velora.mcsmoke
OLD=com.velora.multiclone
NEW=com.tiralta.hamzad
CLS=com.velora.multiclone
HOST=$OLD
DIR=/sdcard/Documents/HamzadSmoke
PW='Gold-Hamzad-1405'
ALIAS=mcsmoke_hwleg
RESULT=0
adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "API $SDK" | tee $OUT/result.txt
adb logcat -G 16M || true
adb install -r apks/probe.apk 2>&1 | tail -1
adb install -r apks/host-bridge.apk 2>&1 | tail -1
adb shell "rm -rf $DIR; mkdir -p $DIR" || true
timeout 30 adb shell svc power stayon true >/dev/null 2>&1 || true
timeout 30 adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1 || true

res() { echo "$*" | tee -a $OUT/result.txt; }
verdict() { if [ "$2" = 1 ]; then res "CASE $1 PASS"; else res "CASE $1 FAIL"; RESULT=1; fi; }
kv() { echo "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed "s/^ *$2=//"; }
stop_all() { for h in $OLD $NEW $PKG; do timeout 30 adb shell am force-stop $h >/dev/null 2>&1; done; sleep 3; }
grant() {
  timeout 30 adb shell appops set --uid $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 \
    || timeout 30 adb shell appops set $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
}
vcode() { timeout 30 adb shell dumpsys package $1 2>/dev/null | tr -d '\r' | grep -oE 'versionCode=[0-9]+' | head -1 | cut -d= -f2; }
LINE=""
step() {
  local act=$1 tag=$2 st=$3; shift 3
  adb logcat -c >/dev/null 2>&1 || true
  timeout 30 adb shell am start -f 0x18000000 -n $HOST/$CLS.$act --es pkg $PKG --es step $st "$@" >/dev/null 2>&1
  LINE=""
  for i in $(seq 1 100); do
    LINE=$(timeout 30 adb logcat -d -s MCSMOKE:I 2>/dev/null | grep "$tag step=$st" | tail -1 | sed "s/^.*$tag /$tag /")
    [ -n "$LINE" ] && break
    sleep 3
  done
  res "  [$HOST] $(echo "$LINE" | cut -c1-900)"
}
dw() { step DeleteWipeSmokeActivity DWSMOKE "$@"; }
sb() { step SafeBackupSmokeActivity SAFESMOKE "$@" --es dir $DIR; }
PROBE=""
ROUTES=""
probe_wait() {
  PROBE=""
  for i in $(seq 1 30); do
    PROBE=$(timeout 30 adb logcat -d -s MCSMOKE:I 2>/dev/null | grep "TARGET_STARTED" | tail -1)
    [ -n "$PROBE" ] && break
    sleep 3
  done
  sleep 2
  ROUTES=$(timeout 30 adb logcat -d -s HzKeyRoute:I 2>/dev/null | tr -d '\r' | sed 's/^.*HzKeyRoute *: //' | grep "$ALIAS" | sort -u)
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|hwtok|hwrot|hwrotNew|hwkey|hwgen|hwerr)=[^ ]*' | tr '\n' ' ')"
  [ -n "$ROUTES" ] && echo "$ROUTES" | sed 's/^/    route: /' | tee -a $OUT/result.txt
}
launch() { stop_all; dw launch --ei slot $1; probe_wait; }
hwmark() { timeout 30 adb shell "run-as $1 sh -c 'mkdir -p blackbox/data/user/$2/$PKG/files && echo 1 > blackbox/data/user/$2/$PKG/files/hw-add && echo hwmarked'" 2>&1 | tr -d '\r'; }
tokh() { kv "$PROBE" hwtok | cut -d: -f2; }
toks() { kv "$PROBE" hwtok | cut -d: -f1; }
copyf() { echo "$1" | tr ',' '\n' | tr -d '[]' | grep "^$2:" | head -1; }
ALL=$OUT/all-logcat.txt
autocap_lines() { tr -d '\r' < $ALL 2>/dev/null | grep -oE 'AUTOCAP .*$'; }
# wait_auto <regex> <seconds>: waits for an AUTOCAP line matching regex; AUTO = that line
AUTO=""
wait_auto() {
  AUTO=""
  for i in $(seq 1 $(( $2 / 3 ))); do
    AUTO=$(autocap_lines | grep -E "$1" | tail -1)
    [ -n "$AUTO" ] && return 0
    sleep 3
  done
  return 1
}
resumed() { timeout 30 adb shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity:' | head -2 | tr '\n' ' '; }
final() {
  autocap_lines > $OUT/autocap.txt || true
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HzKeyRoute|HamzadKeyMove|HamzadAutoCapture|KeystoreNs|HamzadSafeBackup|HamzadSafeRestore|MultiCloneBackup|AndroidRuntime|FATAL" $ALL 2>/dev/null | tail -400 > $OUT/keys-log.txt || true
  timeout 30 adb exec-out screencap -p > $OUT/last-screen.png 2>/dev/null || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 5200 adb logcat -v threadtime > $ALL 2>/dev/null & )

# ---- P
echo "======== P three copies: shared chip key, own chip key, signed out"
OK=1
[ "$(vcode $OLD)" = 43 ] || { res "  P: bridge versionCode $(vcode $OLD) (want 43)"; OK=0; }
sb mklegacy --es alias $ALIAS
[ "$(kv "$LINE" exists)" = true ] || OK=0
sb mklegacy --es alias "hamzad:1:$PKG:$ALIAS"
[ "$(kv "$LINE" exists)" = true ] || OK=0
sb mklegacy --es alias "hamzad:2:$PKG:mcsmoke_own2"
[ "$(kv "$LINE" exists)" = true ] || OK=0
dw prepare; probe_wait
stop_all
dw reclone
[ "$(kv "$LINE" created)" = "[2]" ] || { res "  P: third copy not made in slot 2"; OK=0; }
for sl in 0 1; do
  stop_all
  res "  P: slot $sl $(hwmark $OLD $sl)"
  launch $sl
  [ "$(toks)" = new ] && [ "$(kv "$PROBE" hwkey)" = yes ] && [ "$(kv "$PROBE" hwgen)" = 0 ] \
    || { res "  P: slot $sl did not store its session under a chip key"; OK=0; }
  H=$(tokh)
  launch $sl
  [ "$(kv "$PROBE" hwtok)" = "ok:$H" ] || { res "  P: slot $sl session not readable on reopen"; OK=0; }
  eval "H$sl=\$H"
done
[ -n "${H0:-}" ] && [ -n "${H1:-}" ] && [ "$H0" != "$H1" ] || OK=0
stop_all
sb hwkeys
HW=$(kv "$LINE" copies)
C0=$(copyf "$HW" 0); C1=$(copyf "$HW" 1); C2=$(copyf "$HW" 2)
res "  P: slot0 $C0 | slot1 $C1 | slot2 $C2"
[ -n "$C2" ] || { res "  P: no copy in slot 2"; OK=0; }
echo "$C0" | grep -q "legacy=$ALIAS:" || { res "  P: slot 0 not listed with the shared key"; OK=0; }
echo "$C1" | grep -qE "own=[1-9]" || { res "  P: slot 1 own chip key not listed"; OK=0; }
echo "$C2" | grep -qE "own=[1-9]" || { res "  P: slot 2 own chip key not listed"; OK=0; }
for c in "$C0" "$C1" "$C2"; do
  echo "$c" | grep -q "chip=true" || { res "  P: a copy without chip keys: $c"; OK=0; }
  echo "$c" | grep -q "capturing=false" || { res "  P: «ضبط کلید» already on: $c"; OK=0; }
done
verdict P-three-copies-no-capture-toggled $OK

one_at_a_time() {
  SEQ=$(autocap_lines | grep -E '^AUTOCAP (open|stopped) ' | sed -E 's/^AUTOCAP (open|stopped) copy=([^ ]*).*/\1 \2/')
  echo "$SEQ" | sed 's/^/    seq: /' | tee -a $OUT/result.txt
  echo "$SEQ" | awk 'BEGIN{o=""; bad=0} $1=="open"{ if(o!="") bad=1; o=$2 } $1=="stopped"{ if($2!=o) bad=1; o="" } END{exit bad}'
}

# ---- A
echo "======== A «پشتیبان‌گیری الان» (handler only, nothing toggled)"
grant
sb setup --es password "$PW" --es hint 'tala'
sb press
OK=1
wait_auto 'phase=RECORDING index=1 of=3' 60 || { res "  A: the run did not start with 3 copies: $(autocap_lines | tail -2)"; OK=0; }
res "  A: $AUTO"
# slots 0 and 1 are recorded by themselves; slot 2 (signed out) stops the run on the sign-in prompt
wait_auto 'phase=SIGN_IN .*copy=com.velora.mcsmoke@2 ' 420 || { res "  A: no sign-in prompt for slot 2: $(autocap_lines | tail -3)"; OK=0; }
res "  A: $AUTO"
echo "$AUTO" | grep -q "com.velora.mcsmoke@0:RECORDED" || { res "  A: slot 0 not recorded"; OK=0; }
echo "$AUTO" | grep -q "com.velora.mcsmoke@1:RECORDED" || { res "  A: slot 1 not recorded"; OK=0; }
# one copy at a time: every "open" after the first follows the "stopped" of the copy before it
one_at_a_time || { res "  A: two copies open at once"; OK=0; }
verdict A-automatic-capture-one-copy-at-a-time $OK

# ---- S
echo "======== S signed-out copy: prompt, sign in, «ادامه»"
OK=1
RA=$(resumed); res "  S: resumed: $RA"
echo "$RA" | grep -q "SafeBackupActivity" || { res "  S: Hamzad's screen is not in front on the prompt"; OK=0; }
res "  S: copy processes running on the prompt: $(timeout 30 adb shell ps -A 2>/dev/null | tr -d '\r' | grep -c "$OLD:p")"
# the owner: «باز کردن نسخه», signs in (the probe's marker makes its session, under the shared chip key)
res "  S: slot 2 $(hwmark $OLD 2)"
sb autocap --es action open
probe_wait
[ "$(toks)" = new ] && [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  S: slot 2 sign-in did not use the chip key"; OK=0; }
H2=$(tokh)
sleep 3
sb autocap --es action continue
wait_auto 'phase=(DONE|FAILED|CANCELLED)' 300 || { res "  S: the run did not end: $(autocap_lines | tail -3)"; OK=0; }
res "  S: $AUTO"
echo "$AUTO" | grep -q "com.velora.mcsmoke@2:RECORDED" || { res "  S: slot 2 not recorded after the sign-in"; OK=0; }
verdict S-signed-out-copy-waits-for-sign-in $OK

# ---- D
echo "======== D the backup written at the end"
OK=1
echo "$AUTO" | grep -q "phase=DONE" && echo "$AUTO" | grep -q "backup=ok copies=3" || { res "  D: no backup of 3 copies"; OK=0; }
RA=$(resumed); res "  D: resumed: $RA"
echo "$RA" | grep -q "SafeBackupActivity" || { res "  D: the final screen is not in front"; OK=0; }
timeout 30 adb exec-out screencap -p > $OUT/done-screen.png 2>/dev/null || true
one_at_a_time || { res "  D: two copies open at once"; OK=0; }
[ "$(echo "$SEQ" | grep -c '^open ')" = 4 ] || { res "  D: want 4 automatic opens (slots 0, 1, 2, 2 after the sign-in)"; OK=0; }
stop_all
sb hwkeys
HW=$(kv "$LINE" copies)
for sl in 0 1 2; do
  c=$(copyf "$HW" $sl)
  echo "$c" | grep -q "capturing=true" && echo "$c" | grep -qE "recorded=[1-9]" || { res "  D: slot $sl: $c"; OK=0; }
done
F=$(timeout 30 adb shell "ls -t $DIR" | tr -d '\r' | grep -m1 '^hamzad-safe-.*\.hmzb$'); res "  D: file=$F"
[ -n "$F" ] || OK=0
sb inspect --es password "$PW"
E=$(kv "$LINE" entries); res "  D: $E"
for sl in 0 1 2; do
  echo "$E" | grep -qE "$PKG@$sl:[^,]*:hw=true:hwops=[1-9]" || { res "  D: slot $sl without recorded operations in the backup"; OK=0; }
done
# the value each copy re-encrypted last in the old app (its last automatic open)
for sl in 0 1 2; do
  RW=$(tr -d '\r' < $ALL | grep "TARGET_STARTED" | grep "/user/$sl/$PKG/files" | tail -1 | grep -oE 'hwrotNew=[^ ]*' | cut -d= -f2)
  res "  D: slot $sl last value in the old app: ${RW:-unknown}"
  eval "RW$sl=\$RW"
done
verdict D-backup-carries-records-of-all $OK

# ---- R
echo "======== R Tiralta Hamzad 0.2.45 restores: all signed in, no key generation"
stop_all
res "  install 0.2.45: $(timeout 180 adb install -r apks/host-new45.apk 2>&1 | tr -d '\r' | tail -1) vc=$(vcode $NEW)"
HOST=$NEW
grant
OK=1
[ "$(vcode $NEW)" = 48 ] || { res "  R: versionCode $(vcode $NEW) (want 48)"; OK=0; }
sb restore --es password "$PW"
[ "$(kv "$LINE" restored)" = 3 ] || { res "  R: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) error=$(kv "$LINE" error)"; OK=0; }
SL=$(kv "$LINE" slots)
for sl in 0 1 2; do
  to=$(echo "$SL" | tr ',' '\n' | grep "^$PKG@$sl>" | cut -d'>' -f2); to=${to:-$sl}
  eval "WANT=\${H$sl:-x}"
  launch $to
  [ "$(kv "$PROBE" hwtok)" = "ok:$WANT" ] || { res "  R: slot $sl (now $to) session: hwtok=$(kv "$PROBE" hwtok) want ok:$WANT err=$(kv "$PROBE" hwerr)"; OK=0; }
  eval "WR=\${RW$sl:-}"
  if [ -n "$WR" ]; then
    [ "$(kv "$PROBE" hwrot)" = "ok:$WR" ] || { res "  R: slot $sl last re-encrypted value: hwrot=$(kv "$PROBE" hwrot) want ok:$WR"; OK=0; }
  else
    echo "$(kv "$PROBE" hwrot)" | grep -q '^ok:' || { res "  R: slot $sl last re-encrypted value: hwrot=$(kv "$PROBE" hwrot)"; OK=0; }
  fi
  [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  R: slot $sl made a new key"; OK=0; }
  echo "$ROUTES" | grep -q "$PKG@$to replay alias=$ALIAS" || { res "  R: slot $sl: no answer from the records in the log"; OK=0; }
done
verdict R-all-signed-in-in-0.2.45-without-keygen $OK

final
