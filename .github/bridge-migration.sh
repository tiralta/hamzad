#!/usr/bin/env bash
# Bridge update of the OLD app (workflow bridge.yml on branch bridge/velora-0.2.36b; not part of build.yml).
# apks/host.apk        = the real 0.2.36 code (d8d15b8, com.velora.multiclone vc39), what the owner's phone runs
# apks/host-bridge.apk = this branch: 0.2.36 + device identity, the slots' Google services and hwKeys flags in
#                        «پشتیبان امن» (com.velora.multiclone vc40), installed OVER the old app
# apks/host-new.apk    = Tiralta Hamzad 0.2.43 (com.tiralta.hamzad), apks/probe.apk its smoke probe
# All debug builds, same debug key. Proves the owner's path:
#   P  old app: copies in slots 0 and 1 of the probe, each with a login (prefs+DB+file token, Keystore AES
#      token bound to ANDROID_ID) and an AccountManager account                                   (setup)
#   G0 old app: stand-in Google sign-in of slot 0 (com.google account + Play-services-like files)    (setup)
#   U  bridge installed over the old app (adb install -r): versionCode 40, copies, logins, accounts,
#      ANDROID_IDs, the stand-in Google account and Play services data of slot 0 all unchanged     (gate)
#   S  bridge: «پشتیبان امن» to the phone folder                                                     (gate)
#   R  new app (installed beside it) reads the bridge's file: both copies with id=true, slot 0's
#      Play services with its Google account and id, format 3                                       (gate)
#   K  new app restores: both copies with token, account, password                                  (gate)
#   M  restored copies keep the ANDROID_ID they had in the old app; the ANDROID_ID-bound session opens (gate)
#   G  restored slot 0 has the stand-in Google account (password), Play services' files and ANDROID_ID;
#      app_chimera not carried                                                                     (gate)
#   O  old (bridge) app's copies untouched                                                          (info)
#   I  old app uninstalled: the new app's copies still start with their login                       (gate)
set -u
OUT=smoke-out; mkdir -p $OUT
. "$(dirname "$0")/adb-retry.sh"
. "$(dirname "$0")/google-standin.sh"
export ADB_RETRY_LOG=$OUT/adb-retries.txt; : > $ADB_RETRY_LOG
adb_retry_install "${RUNNER_TEMP:-/tmp}/adb-retry-bin"
PKG=com.velora.mcsmoke
OLD=com.velora.multiclone
NEW=com.tiralta.hamzad
CLS=com.velora.multiclone   # namespace: activity classes keep this name in both apps
HOST=$OLD
DIR=/sdcard/Documents/HamzadSmoke
PW='Gold-Hamzad-1405'
RESULT=0
adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "API $SDK" | tee $OUT/result.txt
adb logcat -G 16M || true
adb install -r apks/probe.apk 2>&1 | tail -1
adb install -r apks/host.apk 2>&1 | tail -1
adb shell "rm -rf $DIR; mkdir -p $DIR" || true

res() { echo "$*" | tee -a $OUT/result.txt; }
verdict() { if [ "$2" = 1 ]; then res "CASE $1 PASS"; else res "CASE $1 FAIL"; RESULT=1; fi; }
info() { if [ "$2" = 1 ]; then res "CASE $1 (info) yes"; else res "CASE $1 (info) no"; fi; }
kv() { echo "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed "s/^ *$2=//"; }
stop_all() {
  for h in $OLD $NEW $PKG; do timeout 30 adb shell am force-stop $h >/dev/null 2>&1; done; sleep 3
}
grant() {
  timeout 30 adb shell appops set --uid $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 \
    || timeout 30 adb shell appops set $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
  res "  appops $HOST: $(timeout 30 adb shell appops get $HOST MANAGE_EXTERNAL_STORAGE 2>/dev/null | tr -d '\r' | head -1)"
}
vcode() { timeout 30 adb shell dumpsys package $1 2>/dev/null | tr -d '\r' | grep -oE 'versionCode=[0-9]+' | head -1 | cut -d= -f2; }
nfiles() { timeout 30 adb shell "ls $DIR 2>/dev/null" | tr -d '\r' | grep -c '^hamzad-safe-.*\.hmzb$'; }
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
  res "  [$HOST] $LINE"
}
dw() { step DeleteWipeSmokeActivity DWSMOKE "$@"; }
sb() { step SafeBackupSmokeActivity SAFESMOKE "$@" --es dir $DIR; }
PROBE=""
probe_wait() {
  PROBE=""
  for i in $(seq 1 30); do
    PROBE=$(timeout 30 adb logcat -d -s MCSMOKE:I 2>/dev/null | grep "TARGET_STARTED" | tail -1)
    [ -n "$PROBE" ] && break
    sleep 3
  done
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|login|acct|acctPw|acctTok|gacct|gacctOk|gacctAdded|aid|bound)=[^ ]*' | tr '\n' ' ')"
}
tok() { kv "$PROBE" login | sed -n 's/^prefs:\([0-9a-f]*\),.*/\1/p'; }
launch_check() {
  stop_all
  dw launch --ei slot $1; probe_wait
  local t; t=$(tok); local a; a=$(kv "$PROBE" acct)
  CHK=1
  [ -n "$t" ] && [ "$t" = "$2" ] || { res "  [$HOST] slot $1: login token $2 -> '$t'"; CHK=0; }
  [ "${a%%:*}" = 1 ] || { res "  [$HOST] slot $1: account missing (acct=$a)"; CHK=0; }
  [ "$(kv "$PROBE" acctPw)" = ok ] || { res "  [$HOST] slot $1: account password acctPw=$(kv "$PROBE" acctPw)"; CHK=0; }
}
final() {
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HamzadSafeBackup|HamzadSafeRestore|HamzadBackup|MultiCloneBackup|AndroidRuntime|FATAL" $OUT/final-logcat.txt | tail -60 > $OUT/backup-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 3300 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- P
echo "======== P prepare (real 0.2.36, $OLD vc$(vcode $OLD))"
res "  old app versionCode: $(vcode $OLD)"
dw prepare; probe_wait
TOK0=$(tok); A0=$(kv "$PROBE" acct); AID0=$(kv "$PROBE" aid); PB0=$(kv "$PROBE" bound)
stop_all
dw launch --ei slot 1; probe_wait
TOK1=$(tok); A1=$(kv "$PROBE" acct); AID1=$(kv "$PROBE" aid); PB1=$(kv "$PROBE" bound)
res "  P: slot0 aid=$AID0 bound=$PB0  slot1 aid=$AID1 bound=$PB1"
OK=1
[ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$TOK0" != "$TOK1" ] || { res "  login tokens: '$TOK0' / '$TOK1'"; OK=0; }
[ "${A0%%:*}" = 1 ] && [ "${A1%%:*}" = 1 ] || { res "  account not created in both copies (acct=$A0 / $A1)"; OK=0; }
echo "$AID0" | grep -qE '^[0-9a-f]{16}$' && echo "$AID1" | grep -qE '^[0-9a-f]{16}$' || { res "  ANDROID_ID not readable"; OK=0; }
[ "$PB0" = ok ] && [ "$PB1" = ok ] || { res "  device-bound session not made: $PB0 / $PB1"; OK=0; }
verdict P-prepare-old $OK
[ $OK = 1 ] || { res "setup failed, nothing else is meaningful"; RESULT=1; final; }

# ---- G0
echo "======== G0 stand-in Google sign-in of slot 0 (old app)"
stop_all
res "  G0: $(gs_mark $OLD 0)"
dw launch --ei slot 0; probe_wait
GADD=$(kv "$PROBE" gacctAdded)
GT=gs$(date +%s%N | sha256sum | head -c 16)
res "  G0: account added=$GADD; gms folder in slot 0: $(gs_has $OLD 0); write: $(gs_write $OLD 0 $GT)"
stop_all
dw launch --ei slot 0; probe_wait
GN0=$(kv "$PROBE" gacct); GOK0=$(kv "$PROBE" gacctOk); GD0=$(gs_read $OLD 0)
res "  G0: gacct=$GN0 gacctOk=$GOK0 data=$GD0 (token $GT)"
GPREP=1
[ "$GADD" = true ] && [ "$GN0" = 1 ] && [ "$GOK0" = ok ] && [ "$GD0" = "$GT,$GT,$GT,$GT" ] || GPREP=0
verdict G0-prepare-google-standin $GPREP

# ---- U
echo "======== U bridge installed over the old app"
stop_all
res "  install bridge: $(timeout 180 adb install -r apks/host-bridge.apk 2>&1 | tr -d '\r' | tail -1)"
VC=$(vcode $OLD); res "  versionCode now: $VC"
OK=1
[ "$VC" = 40 ] || { res "  U: versionCode $VC (want 40)"; OK=0; }
HOST=$OLD
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
UA0=$(kv "$PROBE" aid); UB0=$(kv "$PROBE" bound); UGN=$(kv "$PROBE" gacct); UGOK=$(kv "$PROBE" gacctOk)
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
UA1=$(kv "$PROBE" aid); UB1=$(kv "$PROBE" bound)
UGD=$(gs_read $OLD 0)
res "  U: slot0 aid $AID0 -> $UA0 bound=$UB0 gacct=$UGN gacctOk=$UGOK data=$UGD; slot1 aid $AID1 -> $UA1 bound=$UB1"
[ "$UA0" = "$AID0" ] && [ "$UA1" = "$AID1" ] || { res "  U: ANDROID_ID changed by the update"; OK=0; }
[ "$UB0" = ok ] && [ "$UB1" = ok ] || { res "  U: device-bound session broken by the update"; OK=0; }
if [ $GPREP = 1 ]; then
  [ "$UGN" = 1 ] && [ "$UGOK" = ok ] && [ "$UGD" = "$GT,$GT,$GT,$GT" ] || { res "  U: stand-in Google sign-in of slot 0 changed by the update"; OK=0; }
fi
verdict U-bridge-update-keeps-copies-and-logins $OK

# ---- S
echo "======== S bridge: password + backup to $DIR"
stop_all
grant
sb setup --es password "$PW" --es hint 'tala'
OK=1
[ "$(kv "$LINE" hasPassword)" = true ] || OK=0
sb backup
[ "$(kv "$LINE" copies)" = 2 ] || { res "  S: copies=$(kv "$LINE" copies) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" accounts)" = 2 ] || { res "  S: accounts in the backup: $(kv "$LINE" accounts)"; OK=0; }
N=$(nfiles); res "  S: files in $DIR: $N"
[ "$N" -ge 1 ] 2>/dev/null || OK=0
timeout 30 adb shell "ls -l $DIR" | tr -d '\r' | sed 's/^/    /' | tee -a $OUT/result.txt
verdict S-bridge-backup-to-folder $OK

# ---- R
echo "======== R new app reads the bridge's backup"
stop_all
res "  install new: $(timeout 180 adb install -r apks/host-new.apk 2>&1 | tr -d '\r' | tail -1)"
HOST=$NEW
grant
sb list
OK=1
[ "$(kv "$LINE" found)" -ge 1 ] 2>/dev/null || { res "  R: backup not found by the new app"; OK=0; }
sb inspect --es password "$PW"
RL=$LINE
echo "$RL" | grep -q "$PKG@0:acct=true:[^,]*:id=true" && echo "$RL" | grep -q "$PKG@1:acct=true:[^,]*:id=true" || { res "  R: copies without their ANDROID_ID in the manifest"; OK=0; }
SVC=$(kv "$RL" services); res "  R: services=$SVC format=$(kv "$RL" format) app=$(kv "$RL" app)"
[ "$(kv "$RL" format)" = 3 ] || { res "  R: format $(kv "$RL" format) (want 3: slots' Google services inside)"; OK=0; }
echo "$SVC" | grep -q "$GMSP@0:acct=true:[^,]*:id=true" || { res "  R: slot 0's Play services with its account and id missing"; OK=0; }
echo "$(kv "$RL" app)" | grep -q '(40)' || { res "  R: backup not made by the bridge (vc40)"; OK=0; }
verdict R-new-app-reads-bridge-backup $OK

# ---- K / M / G
echo "======== K new app restores"
sb restore --es password "$PW"
KLINE=$LINE
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  K: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) missing=$(kv "$LINE" missing) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  K: live=$(kv "$LINE" live)"; OK=0; }
GD1=$(gs_read $NEW 0); GA1=$(gs_aid $NEW 0)
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
KA0=$(kv "$PROBE" aid); KB0=$(kv "$PROBE" bound); GN1=$(kv "$PROBE" gacct); GOK1=$(kv "$PROBE" gacctOk)
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
KA1=$(kv "$PROBE" aid); KB1=$(kv "$PROBE" bound)
verdict K-new-app-restores-copies-with-logins $OK
OK=1
res "  M: slot0 ANDROID_ID old $AID0 -> new $KA0 bound=$KB0; slot1 $AID1 -> $KA1 bound=$KB1"
[ "$KA0" = "$AID0" ] && [ "$KA1" = "$AID1" ] || { res "  M: ANDROID_ID not carried"; OK=0; }
[ "$KB0" = ok ] && [ "$KB1" = ok ] || { res "  M: device-bound session after restore: $KB0 / $KB1"; OK=0; }
verdict M-bridge-backup-keeps-android-id-and-session $OK
OK=$GPREP
res "  G: restore google=$(kv "$KLINE" google)"
echo "$(kv "$KLINE" google)" | grep -q "0>0_ok" || { res "  G: slot 0's Google services not restored into slot 0"; OK=0; }
res "  G: after restore data=$GD1 gms aid=$GA1 (slot aid $AID0) probe gacct=$GN1 gacctOk=$GOK1"
[ "$GD1" = "$GT,$GT,$GT,-" ] || { res "  G: Play services data after restore: $GD1 (want $GT x3, no app_chimera file)"; OK=0; }
[ "$GA1" = "$AID0" ] || { res "  G: Play services ANDROID_ID $GA1, want $AID0"; OK=0; }
[ "$GN1" = 1 ] && [ "$GOK1" = ok ] || { res "  G: stand-in Google account after restore: gacct=$GN1 gacctOk=$GOK1"; OK=0; }
verdict G-google-sign-in-of-slot-restored $OK

# ---- O
echo "======== O old (bridge) app's copies untouched"
HOST=$OLD
launch_check 0 "$TOK0"
info O-old-app-copy-still-works $CHK

# ---- I
echo "======== I uninstall the old app; the new app's copies keep working"
stop_all
res "  uninstall old: $(timeout 120 adb uninstall $OLD 2>&1 | tr -d '\r' | tail -1)"
HOST=$NEW
OK=1
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
[ "$(kv "$PROBE" aid)" = "$AID0" ] || { res "  I: ANDROID_ID $(kv "$PROBE" aid)"; OK=0; }
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
verdict I-new-app-independent-of-old $OK

final
