#!/usr/bin/env bash
# 0.2.37 applicationId move check (workflow appid-migration.yml; not a build.yml gate).
# apks/host.apk = the real 0.2.36 code (commit d8d15b8, applicationId com.velora.multiclone),
# apks/host-new.apk = this commit (applicationId com.tiralta.hamzad). Both debug builds, same debug key.
# Proves the owner's phone path: copies + «پشتیبان امن» file in the old app, the new app installed side
# by side finds that file, restores it with the password, copies keep their logins, old app removed.
# (First proof: branch diag/appid-migration, run 52742424851, same app code under two ids.)
#   P  old app: copies in slots 0 and 1 of the probe, each with a login (prefs+DB+file token) and an
#      AccountManager account with password                                              (setup)
#   S  old app: «پشتیبان امن» password set, backup to the phone folder                     (gate)
#   N  new app installed next to the old one: no copies, no password, nothing carried over (gate)
#   R  new app finds the old app's backup file in the folder, first-run offer shown        (gate)
#   K  new app restores with the password: both copies back with token, account, password (gate)
#   O  old app's copies untouched after the new app restored (slot 0 token)                (info)
#   B  both apps installed: old slot 0 and new slot 0 copies running at the same time      (gate)
#   L  old absolute paths (/data/user/0/com.velora.multiclone) inside the restored copy files (info)
#   I  old app uninstalled: the new app's copies still start with their login               (gate)
set -u
OUT=smoke-out; mkdir -p $OUT
. "$(dirname "$0")/adb-retry.sh"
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
nfiles() { timeout 30 adb shell "ls $DIR 2>/dev/null" | tr -d '\r' | grep -c '^hamzad-safe-.*\.hmzb$'; }
LINE=""
step() {
  local act=$1 tag=$2 st=$3; shift 3
  adb logcat -c >/dev/null 2>&1 || true
  timeout 30 adb shell am start -f 0x18000000 -n $HOST/$CLS.$act --es pkg $PKG --es step $st "$@" >/dev/null 2>&1
  LINE=""
  for i in $(seq 1 60); do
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
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|login|acct|acctPw|acctTok)=[^ ]*' | tr '\n' ' ')"
  # which host process the copy ran in (uid of the probe line's pid)
  local pid; pid=$(echo "$PROBE" | awk '{print $3}')
  [ -n "$pid" ] && res "  probe pid $pid uid: $(timeout 30 adb shell ps -A -o PID,USER,NAME 2>/dev/null | tr -d '\r' | awk -v p=$pid '$1==p{print $2" "$3}')"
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
  grep -E "HamzadSafeBackup|HamzadBackup|AndroidRuntime|FATAL" $OUT/final-logcat.txt | tail -40 > $OUT/backup-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 3000 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- P
echo "======== P prepare (old app $OLD)"
HOST=$OLD
dw prepare; probe_wait
TOK0=$(tok); A0=$(kv "$PROBE" acct)
AID0=$(kv "$PROBE" aid); PB0=$(kv "$PROBE" bound)
stop_all
dw launch --ei slot 1; probe_wait
TOK1=$(tok); A1=$(kv "$PROBE" acct)
OK=1
[ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$TOK0" != "$TOK1" ] || { res "  login tokens: '$TOK0' / '$TOK1'"; OK=0; }
[ "${A0%%:*}" = 1 ] && [ "${A1%%:*}" = 1 ] || { res "  account not created in both copies (acct=$A0 / $A1)"; OK=0; }
verdict P-prepare-old $OK
[ $OK = 1 ] || { res "setup failed, nothing else is meaningful"; RESULT=1; final; }

# ---- S
echo "======== S old app: password + backup to $DIR"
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
verdict S-old-backup-to-folder $OK

# ---- N
echo "======== N install the new-id app next to the old one"
stop_all
res "  install new: $(timeout 180 adb install -r apks/host-new.apk 2>&1 | tr -d '\r' | tail -1)"
res "  packages: $(timeout 30 adb shell pm list packages | tr -d '\r' | grep -E "package:($OLD|$NEW)$" | tr '\n' ' ')"
res "  uids: old=$(timeout 30 adb shell pm list packages -U $OLD | tr -d '\r' | grep -o 'uid:[0-9]*' | head -1) new=$(timeout 30 adb shell pm list packages -U $NEW | tr -d '\r' | grep -o 'uid:[0-9]*' | head -1)"
HOST=$NEW
grant
sb state
OK=1
timeout 30 adb shell pm list packages | tr -d '\r' | grep -qx "package:$NEW" || { res "  N: new app not installed"; OK=0; }
timeout 30 adb shell pm list packages | tr -d '\r' | grep -qx "package:$OLD" || { res "  N: old app gone"; OK=0; }
[ "$(kv "$LINE" hasPassword)" = false ] || { res "  N: password visible in the new app?"; }
[ "$(kv "$LINE" live)" = "[]" ] || { res "  N: copies already in the new app: $(kv "$LINE" live)"; }
info N-copies-carried-over-automatically $([ "$(kv "$LINE" live)" != "[]" ] && [ -n "$(kv "$LINE" live)" ] && echo 1 || echo 0)
verdict N-new-app-side-by-side $OK

# ---- R
echo "======== R new app finds the old app's backup"
sb list
OK=1
[ "$(kv "$LINE" found)" -ge 1 ] 2>/dev/null || { res "  R: backup not found by the new app"; OK=0; }
sb probe
[ "$(kv "$LINE" offer)" = true ] || { res "  R: first-run restore offer not shown (found=$(kv "$LINE" found))"; OK=0; }
sb inspect --es password "$PW"
echo "$LINE" | grep -q "$PKG@0:acct=true" && echo "$LINE" | grep -q "$PKG@1:acct=true" || { res "  R: new app cannot read both copies from the manifest"; OK=0; }
verdict R-new-app-reads-old-backup $OK

# ---- K
echo "======== K new app restores"
sb restore --es password "$PW"
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  K: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) missing=$(kv "$LINE" missing) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  K: live=$(kv "$LINE" live)"; OK=0; }
[ "$(kv "$LINE" hasPassword)" = true ] || { res "  K: password not remembered"; OK=0; }
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
KA0=$(kv "$PROBE" aid); KB0=$(kv "$PROBE" bound)
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
verdict K-new-app-restores-copies-with-logins $OK
# 0.2.42 (info): a 0.2.36 backup carries no device identity, so a session tied to ANDROID_ID cannot survive it
res "  M: slot 0 ANDROID_ID old app $AID0 -> new app $KA0; device-bound session before=$PB0 after=$KB0"
info M-old-backup-keeps-android-id $([ -n "$AID0" ] && [ "$KA0" = "$AID0" ] && echo 1 || echo 0)
info M-old-backup-keeps-keystore-session $(echo "$KB0" | grep -qE '^(ok|FAIL:aid_changed)$' && echo 1 || echo 0)

# ---- O
echo "======== O old app's copies untouched"
HOST=$OLD
launch_check 0 "$TOK0"
info O-old-app-copy-still-works $CHK

# ---- B
echo "======== B both apps run their copies at the same time"
stop_all
HOST=$OLD; dw launch --ei slot 0; probe_wait; TB_OLD=$(tok)
HOST=$NEW; dw launch --ei slot 0; probe_wait; TB_NEW=$(tok)
sleep 5
PS=$(timeout 30 adb shell ps -A -o USER,PID,NAME 2>/dev/null | tr -d '\r')
echo "$PS" | grep -E "$PKG|multiclone|tiralta" | sed 's/^/    /' | tee -a $OUT/result.txt
UOLD=$(timeout 30 adb shell pm list packages -U $OLD | tr -d '\r' | grep -o 'uid:[0-9]*' | head -1 | cut -d: -f2)
UNEW=$(timeout 30 adb shell pm list packages -U $NEW | tr -d '\r' | grep -o 'uid:[0-9]*' | head -1 | cut -d: -f2)
NUSERS=$(echo "$PS" | awk -v p=$PKG '$3==p || index($3,p":")==1 {print $1}' | sort -u | wc -l)
res "  B: copy processes of $PKG under $NUSERS different host users (old uid $UOLD, new uid $UNEW); tokens old='$TB_OLD' new='$TB_NEW'"
OK=1
[ "$NUSERS" -ge 2 ] || OK=0
[ "$TB_OLD" = "$TOK0" ] && [ "$TB_NEW" = "$TOK0" ] || OK=0
verdict B-both-apps-run-copies-at-once $OK

# ---- L
echo "======== L old package paths inside the restored copy (new app)"
L=$(timeout 60 adb shell "run-as $NEW sh -c 'cd blackbox 2>/dev/null && grep -rl $OLD data/user/*/$PKG data/user_de/*/$PKG 2>/dev/null | head -20'" 2>&1 | tr -d '\r')
res "  files of the restored copy naming $OLD: $(echo "$L" | grep -c . ) $(echo $L | head -c 600)"
info L-restored-copy-has-no-old-paths $([ -z "$L" ] && echo 1 || echo 0)

# ---- I
echo "======== I uninstall the old app; the new app's copies keep working"
stop_all
res "  uninstall old: $(timeout 120 adb uninstall $OLD 2>&1 | tr -d '\r' | tail -1)"
HOST=$NEW
OK=1
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
verdict I-new-app-independent-of-old $OK

final
