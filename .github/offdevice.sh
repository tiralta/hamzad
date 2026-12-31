#!/usr/bin/env bash
# 0.2.22 «پشتیبان رمزدار» off-device smoke (.github/workflows/delete-wipe.yml, job offdevice).
# Question (owner): do the copies (data, logins, AccountManager accounts) survive uninstalling
# Hamzad? The backup is encrypted with the user's password (Argon2id) and kept outside the app.
# On the emulator the phone folder is a plain directory (/sdcard/Documents/HamzadSmoke) read with
# MANAGE_EXTERNAL_STORAGE (debug builds only, granted with appops), instead of the system folder
# picker; Google Drive is not tested here.
#   P  prepare  : copies in slots 0 and 1 of the probe, each with a login (prefs+DB+file token) and
#                 an AccountManager account with password                                 (setup)
#   S  backup   : password set, «پشتیبان‌گیری الان» -> one .hmzb file with 2 copies + accounts (gate)
#   X  secret   : the backup file does not contain the login tokens, the account name or the
#                 password in readable form, and is not a plain zip                        (gate)
#   U  uninstall: `adb uninstall $HOST` -> the backup file is still there  (gate)
#   R  reinstall: Hamzad installed again: no copies, no password; the backup is found     (gate)
#   W  wrong pw : restore with a wrong password -> nothing restored, no password kept     (gate)
#   K  right pw : restore -> both copies back in slots 0/1 with login token, account and
#                 password; the password is remembered for the automatic backup          (gate)
#   K2 0.2.41   : the grid order, folder, pin and «مورد علاقه» of the copies come back as in the backup (gate)
#   K3 0.2.42   : after uninstall + restore each copy has the ANDROID_ID it had before the backup and
#                 its device-bound session (Keystore AES token + ANDROID_ID check) still opens; the
#                 copy restored into another slot (F) keeps its own id too                 (gate)
#   G  0.2.43   : a slot's Google services come back with the copies (CI has no Google account: a
#                 stand-in "com.google" account made in slot 0 by the probe copy, Play-services-like
#                 files in slot 0's com.google.android.gms data): after uninstall + restore slot 0 has
#                 the account with its password, the files, Play services' ANDROID_ID; app_chimera
#                 (downloaded modules) is not carried                                        (gate)
#   F  again    : restoring slot 0 again lands in the free slot 2; slot 0 is untouched    (gate)
#   A  auto     : the automatic backup (SafeBackupWorker) writes a new file with 3 copies using
#                 the remembered key, without asking for the password                    (gate)
#   H  0.2.38   : a restore started in the background (debug: each copy held 12 s) goes on after
#                 HOME and another app is opened, and finishes by itself; each copy once  (gate)
#   Z  0.2.38   : Hamzad killed (kill -9) mid-restore; the next start continues the job; copies
#                 already restored are not restored again, none twice                    (gate)
#   D  0.2.39   : «بازیابی از Google Drive» job path with a local stand-in for Drive (debug
#                 LocalDriveApi: ranged, slow): wrong password refused after the head download;
#                 right password -> the rest downloads INSIDE the background job, Hamzad killed
#                 mid-way, the next start continues the download from the bytes it had (Range)
#                 and finishes every copy once                                            (gate)
set -u
OUT=smoke-out; mkdir -p $OUT
. "$(dirname "$0")/adb-retry.sh"
. "$(dirname "$0")/google-standin.sh"
export ADB_RETRY_LOG=$OUT/adb-retries.txt; : > $ADB_RETRY_LOG
adb_retry_install "${RUNNER_TEMP:-/tmp}/adb-retry-bin"
PKG=com.velora.mcsmoke
HOST=com.tiralta.hamzad      # applicationId since 0.2.37
CLS=com.velora.multiclone    # namespace: activity/service classes keep this name
DIR=/sdcard/Documents/HamzadSmoke
PW='Gold-Hamzad-1405'
BAD='wrong-password-99'
RESULT=0
adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "API $SDK" | tee $OUT/result.txt
adb logcat -G 16M || true
adb install -r apks/probe.apk 2>&1 | tail -1
adb install -r apks/host.apk 2>&1 | tail -1
adb shell "rm -rf $DIR; mkdir -p $DIR" || true

res() { echo "$*" | tee -a $OUT/result.txt; }
verdict() { if [ "$2" = 1 ]; then res "CASE $1 PASS"; else res "CASE $1 FAIL"; RESULT=1; fi; }
kv() { echo "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed "s/^ *$2=//"; }
stop_all() { timeout 30 adb shell am force-stop $HOST >/dev/null 2>&1; timeout 30 adb shell am force-stop $PKG >/dev/null 2>&1; sleep 3; }
grant() {
  timeout 30 adb shell appops set --uid $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 \
    || timeout 30 adb shell appops set $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
  res "  appops: $(timeout 30 adb shell appops get $HOST MANAGE_EXTERNAL_STORAGE 2>/dev/null | tr -d '\r' | head -1)"
}
nfiles() { timeout 30 adb shell "ls $DIR 2>/dev/null" | tr -d '\r' | grep -c '^hamzad-safe-.*\.hmzb$'; }
LINE=""
# step <activity> <tag> <step> [extra am args...] : LINE = the activity's "<tag> step=<step>" line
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
  res "  $LINE"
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
# launch_check <slot> <token> : the copy in <slot> starts with <token>, its account and password
launch_check() {
  stop_all
  dw launch --ei slot $1; probe_wait
  local t; t=$(tok); local a; a=$(kv "$PROBE" acct)
  CHK=1
  [ -n "$t" ] && [ "$t" = "$2" ] || { res "  slot $1: login token $2 -> '$t'"; CHK=0; }
  [ "${a%%:*}" = 1 ] || { res "  slot $1: account missing (acct=$a)"; CHK=0; }
  [ "$(kv "$PROBE" acctPw)" = ok ] || { res "  slot $1: account password acctPw=$(kv "$PROBE" acctPw)"; CHK=0; }
}
final() {
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HamzadSafeBackup|HamzadBackup|AndroidRuntime|FATAL" $OUT/final-logcat.txt | tail -30 > $OUT/backup-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 3000 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- P
echo "======== P prepare"
dw prepare; probe_wait
TOK0=$(tok); A0=$(kv "$PROBE" acct)
AID0=$(kv "$PROBE" aid); PB0=$(kv "$PROBE" bound)
stop_all
dw launch --ei slot 1; probe_wait
TOK1=$(tok); A1=$(kv "$PROBE" acct)
AID1=$(kv "$PROBE" aid); PB1=$(kv "$PROBE" bound)
res "  P: aid slot0=$AID0 bound=$PB0  slot1=$AID1 bound=$PB1"
OK=1
[ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$TOK0" != "$TOK1" ] || { res "  login tokens: '$TOK0' / '$TOK1'"; OK=0; }
[ "${A0%%:*}" = 1 ] && [ "${A1%%:*}" = 1 ] || { res "  account not created in both copies (acct=$A0 / $A1)"; OK=0; }
verdict P-prepare $OK
[ $OK = 1 ] || { res "setup failed, nothing else is meaningful"; RESULT=1; final; }

# ---- G prepare (0.2.43): stand-in Google sign-in of slot 0
echo "======== G prepare: stand-in Google account + Play services data in slot 0"
stop_all
res "  G: $(gs_mark $HOST 0)"
dw launch --ei slot 0; probe_wait
GADD=$(kv "$PROBE" gacctAdded)
GT=gs$(date +%s%N | sha256sum | head -c 16)
res "  G: account added=$GADD; gms folder in slot 0: $(gs_has $HOST 0); write: $(gs_write $HOST 0 $GT)"
stop_all
dw launch --ei slot 0; probe_wait
GN0=$(kv "$PROBE" gacct); GOK0=$(kv "$PROBE" gacctOk)
GD0=$(gs_read $HOST 0)
res "  G: before backup gacct=$GN0 gacctOk=$GOK0 data=$GD0 (token $GT)"
GPREP=1
[ "$GADD" = true ] && [ "$GN0" = 1 ] && [ "$GOK0" = ok ] || GPREP=0
[ "$GD0" = "$GT,$GT,$GT,$GT" ] || GPREP=0
[ $GPREP = 1 ] || res "  G: stand-in not set up (account added=$GADD gacct=$GN0 ok=$GOK0 data=$GD0)"

# ---- S
echo "======== S password + backup to $DIR"
stop_all
grant
sb setup --es password "$PW" --es hint 'tala'
OK=1
[ "$(kv "$LINE" hasPassword)" = true ] || OK=0
[ "$(kv "$LINE" ready)" = true ] || { res "  S: not ready after setup (dir not usable?)"; OK=0; }
# 0.2.41 (owner): the copies' arrangement must come back as it was: slot 1 first and pinned, slot 0 in a
# folder «HZ», the app starred. The restore commits slot 0 before slot 1, so placing each copy as it is
# committed (0.2.38-0.2.40) gives a different grid.
sb look --es order "1,0" --es pin 1 --es folder 0
LOOK0=$(echo "$LINE" | sed 's/^.*step=look //')
echo "$LOOK0" | grep -q "^top=\[$PKG@1,folder:HZ\] folders=\[HZ=$PKG@0\] pins=\[$PKG@1\] favorite=true" || { res "  S: test arrangement not set: $LOOK0"; OK=0; }
sb backup
SLINE=$LINE
[ "$(kv "$LINE" copies)" = 2 ] || { res "  S: copies=$(kv "$LINE" copies) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" accounts)" = 2 ] || { res "  S: accounts in the backup: $(kv "$LINE" accounts)"; OK=0; }
N=$(nfiles); res "  S: files in $DIR: $N"
[ "$N" -ge 1 ] 2>/dev/null || OK=0
sb inspect --es password "$PW"
echo "$LINE" | grep -q "$PKG@0:acct=true" && echo "$LINE" | grep -q "$PKG@1:acct=true" || { res "  S: manifest does not list both copies with accounts"; OK=0; }
# 0.2.44 (owner): no hint in the clear in the file any more (kept only on this phone)
[ "$(kv "$LINE" hint)" = null ] || { res "  S: hint in the file: $(kv "$LINE" hint)"; OK=0; }
verdict S-backup-to-folder $OK

# ---- X
echo "======== X the backup file is not readable without the password"
F=$(timeout 30 adb shell "ls $DIR" | tr -d '\r' | grep '^hamzad-safe-.*\.hmzb$' | tail -1)
OK=1
timeout 120 adb pull "$DIR/$F" $OUT/backup.hmzb >/dev/null 2>&1 || { res "  X: pull failed ($F)"; OK=0; }
SZ=$(stat -c %s $OUT/backup.hmzb 2>/dev/null || echo 0); res "  X: $F size=$SZ head=$(head -c 8 $OUT/backup.hmzb | od -An -tx1 | tr -d ' \n')"
[ "$SZ" -gt 1000 ] 2>/dev/null || { res "  X: file too small"; OK=0; }
# 0.2.44: sealed outer layer (HMZS) and nothing readable: tokens, account, password, hint, package names, ANDROID_IDs
[ "$(head -c 4 $OUT/backup.hmzb)" = HMZS ] || { res "  X: not sealed (head $(head -c 4 $OUT/backup.hmzb | od -An -c | tr -d ' '))"; OK=0; }
LEAK=$(python3 - "$OUT/backup.hmzb" "$TOK0" "$TOK1" "smoke@hamzad" "$PW" "mail_login" "session.txt" "tala" "$PKG" "com.google.android.gms" "$AID0" "$AID1" "manifest.json" "HMZB" <<'PY'
import sys
data = open(sys.argv[1], "rb").read()
for s in sys.argv[2:]:
    if s and (s.encode() in data or s.encode("utf-16-le") in data):
        print(s)
PY
)
[ -z "$LEAK" ] || { res "  X: READABLE in the backup: $(echo $LEAK)"; OK=0; }
[ "$(head -c 2 $OUT/backup.hmzb)" = PK ] && { res "  X: backup is a plain zip"; OK=0; }
rm -f $OUT/backup.hmzb $OUT/needle.bin
verdict X-backup-encrypted $OK

# ---- U
echo "======== U uninstall Hamzad"
stop_all
res "  uninstall: $(timeout 120 adb uninstall $HOST 2>&1 | tr -d '\r' | tail -1)"
sleep 3
OK=1
[ -z "$(timeout 30 adb shell pm list packages $HOST | tr -d '\r' | grep -x "package:$HOST")" ] || { res "  U: Hamzad still installed"; OK=0; }
N2=$(nfiles); res "  U: files in $DIR after uninstall: $N2 (before: $N)"
[ "$N2" = "$N" ] || OK=0
timeout 30 adb shell "ls -l $DIR" | tr -d '\r' | sed 's/^/    /' | tee -a $OUT/result.txt
verdict U-backup-survives-uninstall $OK

# ---- R
echo "======== R reinstall Hamzad"
res "  install: $(timeout 180 adb install -r apks/host.apk 2>&1 | tr -d '\r' | tail -1)"
grant
sb state
OK=1
[ "$(kv "$LINE" hasPassword)" = false ] || { res "  R: password survived the uninstall?"; OK=0; }
[ "$(kv "$LINE" live)" = "[]" ] || { res "  R: copies listed right after reinstall: $(kv "$LINE" live)"; OK=0; }
sb list
[ "$(kv "$LINE" found)" -ge 1 ] 2>/dev/null || { res "  R: backup not found after reinstall"; OK=0; }
sb probe
[ "$(kv "$LINE" offer)" = true ] || { res "  R: first-run restore offer not shown (found=$(kv "$LINE" found))"; OK=0; }
verdict R-reinstall-finds-backup $OK

# ---- W
echo "======== W wrong password"
sb restore --es password "$BAD"
OK=1
[ "$(kv "$LINE" wrong)" = true ] || { res "  W: wrong password not detected"; OK=0; }
[ "$(kv "$LINE" restored)" = 0 ] || OK=0
[ "$(kv "$LINE" live)" = "[]" ] || { res "  W: copies appeared: $(kv "$LINE" live)"; OK=0; }
[ "$(kv "$LINE" hasPassword)" = false ] || { res "  W: wrong password was kept"; OK=0; }
verdict W-wrong-password-restores-nothing $OK

# ---- K
echo "======== K right password"
sb restore --es password "$PW"
KLINE=$LINE
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  K: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) missing=$(kv "$LINE" missing) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  K: live=$(kv "$LINE" live)"; OK=0; }
[ "$(kv "$LINE" hasPassword)" = true ] || { res "  K: password not remembered for the automatic backup"; OK=0; }
# 0.2.43: what Play services in slot 0 has right after the restore, before any copy starts there
GD1=$(gs_read $HOST 0); GA1=$(gs_aid $HOST 0)
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
GN1=$(kv "$PROBE" gacct); GOK1=$(kv "$PROBE" gacctOk)
R0=$(kv "$PROBE" runs)
KA0=$(kv "$PROBE" aid); KB0=$(kv "$PROBE" bound)
launch_check 1 "$TOK1"; [ $CHK = 1 ] || OK=0
KA1=$(kv "$PROBE" aid); KB1=$(kv "$PROBE" bound)
res "  K: aid slot0 $AID0 -> $KA0 bound=$KB0  slot1 $AID1 -> $KA1 bound=$KB1"
verdict K-restore-both-copies $OK
sb lookstate
LOOK1=$(echo "$LINE" | sed 's/^.*step=lookstate //')
OK=1
[ -n "$LOOK0" ] && [ "$LOOK1" = "$LOOK0" ] || { res "  K2: arrangement before backup: $LOOK0"; res "  K2: after restore:          $LOOK1"; OK=0; }
verdict K2-restore-keeps-arrangement $OK

# ---- F
echo "======== F restore slot 0 again (slot 0 is live) -> free slot"
stop_all
sb restore --es password "$PW" --es only "$PKG@0"
OK=1
[ "$(kv "$LINE" restored)" = 1 ] || { res "  F: restored=$(kv "$LINE" restored) noSlot=$(kv "$LINE" noSlot) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" slots)" = "$PKG@0>2" ] || { res "  F: target slots=$(kv "$LINE" slots), expected $PKG@0>2"; OK=0; }
[ "$(kv "$LINE" live)" = "[0,1,2]" ] || { res "  F: live=$(kv "$LINE" live)"; OK=0; }
launch_check 2 "$TOK0"; [ $CHK = 1 ] || OK=0
FA2=$(kv "$PROBE" aid); FB2=$(kv "$PROBE" bound)
res "  F: slot 2 (restored copy of slot 0) aid=$FA2 bound=$FB2 (slot 0 had $AID0)"
launch_check 0 "$TOK0"; [ $CHK = 1 ] || OK=0
# slot 0 kept its own data: its run counter went on (a restored copy would show the backup's count)
R0b=$(kv "$PROBE" runs)
[ -n "$R0" ] && [ -n "$R0b" ] && [ "$R0b" -gt "$R0" ] 2>/dev/null || { res "  F: slot 0 runs $R0 -> $R0b (overwritten?)"; OK=0; }
verdict F-restore-again-free-slot $OK

# ---- K3 (0.2.42, owner: after a restore the apps ask to sign in again)
OK=1
echo "$AID0" | grep -qE '^[0-9a-f]{16}$' && echo "$AID1" | grep -qE '^[0-9a-f]{16}$' || { res "  K3: ANDROID_ID before backup not readable: '$AID0' / '$AID1'"; OK=0; }
[ "$PB0" = ok ] && [ "$PB1" = ok ] || { res "  K3: device-bound session not made before backup: $PB0 / $PB1"; OK=0; }
[ "$KA0" = "$AID0" ] && [ "$KA1" = "$AID1" ] || { res "  K3: ANDROID_ID changed by the restore: $AID0 -> $KA0, $AID1 -> $KA1"; OK=0; }
[ "$KB0" = ok ] && [ "$KB1" = ok ] || { res "  K3: session after restore: slot0 $KB0 slot1 $KB1"; OK=0; }
[ "$FA2" = "$AID0" ] && [ "$FB2" = ok ] || { res "  K3: copy restored into slot 2: aid $FA2 (want $AID0) bound=$FB2"; OK=0; }
verdict K3-restore-keeps-device-identity-and-session $OK

# ---- G (0.2.43, owner: every restored copy opens already signed in, also with Google)
OK=$GPREP
SVC=$(kv "$SLINE" services)
res "  G: backup services=$SVC format=$(kv "$SLINE" format)"
echo "$SVC" | grep -q "$GMSP@0:acct=true:id=true" || { res "  G: the backup lacks slot 0's Play services with its account and id"; OK=0; }
res "  G: restore google=$(kv "$KLINE" google)"
echo "$(kv "$KLINE" google)" | grep -q "0>0_ok" || { res "  G: slot 0's Google services were not restored into slot 0"; OK=0; }
res "  G: after restore data=$GD1 gms aid=$GA1 (slot aid $AID0) probe gacct=$GN1 gacctOk=$GOK1"
[ "$GD1" = "$GT,$GT,$GT,-" ] || { res "  G: Play services data after restore: $GD1 (want $GT x3 and no app_chimera file)"; OK=0; }
[ "$GA1" = "$AID0" ] || { res "  G: Play services ANDROID_ID $GA1, want $AID0"; OK=0; }
[ "$GN1" = 1 ] && [ "$GOK1" = ok ] || { res "  G: stand-in Google account after restore: gacct=$GN1 gacctOk=$GOK1"; OK=0; }
verdict G-restore-brings-back-slot-google-services $OK

# ---- A
echo "======== A automatic backup with the remembered key"
stop_all
NB=$(nfiles)
sb auto
OK=1
[ "$(kv "$LINE" work)" = SUCCEEDED ] || { res "  A: worker state $(kv "$LINE" work)"; OK=0; }
[ "$(kv "$LINE" newBackup)" = true ] || { res "  A: no new backup (error=$(kv "$LINE" error))"; OK=0; }
NA=$(nfiles); res "  A: files $NB -> $NA"
sb inspect --es password "$PW"
for s in 0 1 2; do echo "$LINE" | grep -q "$PKG@$s:acct=true" || { res "  A: newest backup lacks $PKG@$s"; OK=0; }; done
verdict A-auto-backup-remembered-key $OK

# ---- H (0.2.38, owner: leaving the restore screen started the restore over)
echo "======== H restore goes on in the background (HOME, another app) and finishes by itself"
stop_all
sb jobdismiss
sb state; LIVE0=$(kv "$LINE" live)
LC0=$(wc -l < $OUT/all-logcat.txt 2>/dev/null || echo 0)
sb restorebg --es password "$PW" --el slow 12000
OK=1
[ "$(kv "$LINE" started)" = true ] || { res "  H: not started: $LINE"; OK=0; }
HT=$(kv "$LINE" total); res "  H: copies in the job: $HT, live before: $LIVE0"
sleep 3
sb openrestore; sleep 4
timeout 30 adb exec-out screencap -p > $OUT/h-restore-screen.png 2>/dev/null || true
timeout 40 adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; timeout 30 adb pull /sdcard/ui.xml $OUT/h-restore-ui.xml >/dev/null 2>&1 || true
res "  H: screen percent=$(grep -c '٪' $OUT/h-restore-ui.xml 2>/dev/null) queued=$(grep -c 'در صف' $OUT/h-restore-ui.xml 2>/dev/null) running=$(grep -c 'در حال بازیابی' $OUT/h-restore-ui.xml 2>/dev/null)"
timeout 20 adb shell input keyevent KEYCODE_HOME; sleep 2
timeout 30 adb shell am start -a android.settings.SETTINGS >/dev/null 2>&1; sleep 3
timeout 30 adb exec-out screencap -p > $OUT/h-notification-shade.png 2>/dev/null || true
timeout 20 adb shell dumpsys notification --noredact 2>/dev/null | tr -d '\r' | grep -E "android.title=|android.text=|progress" | grep -i "بازیابی\|progress=" | head -6 | sed 's/^/  H notif: /' | tee -a $OUT/result.txt
sb jobstate; res "  H: mid-run $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total) worker=$(kv "$LINE" worker)"
FIRST_DONE=$(kv "$LINE" done)
timeout 20 adb shell input keyevent KEYCODE_HOME
for i in $(seq 1 40); do
  sleep 5
  ST=$(tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep "HamzadSafeRestore" | grep -c "finished done=")
  [ "$ST" -ge 1 ] && break
done
sb jobstate
res "  H: end $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total) failed=$(kv "$LINE" failed) slots=$(kv "$LINE" slots) live=$(kv "$LINE" live)"
[ "$(kv "$LINE" phase)" = FINISHED ] || { res "  H: restore did not finish in the background"; OK=0; }
[ "$(kv "$LINE" done)" = "$HT" ] || { res "  H: restored $(kv "$LINE" done) of $HT"; OK=0; }
[ "$(kv "$LINE" failed)" = 0 ] || OK=0
NL=$(kv "$LINE" live | tr -d '[]' | tr ',' '\n' | grep -c .); N0=$(echo "$LIVE0" | tr -d '[]' | tr ',' '\n' | grep -c .)
[ "$NL" = $((N0 + HT)) ] || { res "  H: live copies $N0 -> $NL (expected +$HT, never twice)"; OK=0; }
# the restore was not started over: one 'restored <key>' line per copy in the log
NR=$(tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep "HamzadSafeRestore" | grep -c " restored ")
[ "$NR" = "$HT" ] || { res "  H: $NR 'restored' lines for $HT copies"; OK=0; }
verdict H-restore-continues-in-background $OK
sb jobdismiss

# ---- Z (0.2.38): Hamzad killed mid-restore -> continues on the next start, no copy twice
echo "======== Z killed mid-restore, resumes, no duplicate"
stop_all
sb state; LIVE0=$(kv "$LINE" live)
LC0=$(wc -l < $OUT/all-logcat.txt 2>/dev/null || echo 0)
sb restorebg --es password "$PW" --el slow 8000
ZT=$(kv "$LINE" total)
sleep 12   # first copy done (8 s + commit), the second one waiting in its slow phase
sb jobstate; res "  Z: before kill $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total)"
ZD=$(kv "$LINE" done)
P=$(timeout 20 adb shell pidof $HOST | tr -d '\r' | awk '{print $1}')
timeout 20 adb shell "run-as $HOST kill -9 $P" >/dev/null 2>&1 || timeout 20 adb shell "kill -9 $P" >/dev/null 2>&1
sleep 3
res "  Z: killed pid $P; now pid=$(timeout 20 adb shell pidof $HOST | tr -d '\r')"
OK=1
timeout 30 adb shell am start -n $HOST/$CLS.MainActivity >/dev/null 2>&1
for i in $(seq 1 40); do
  sleep 5
  ST=$(tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep "HamzadSafeRestore" | grep -c "finished done=")
  [ "$ST" -ge 1 ] && break
done
sb jobstate
res "  Z: end $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total) failed=$(kv "$LINE" failed) slots=$(kv "$LINE" slots) live=$(kv "$LINE" live)"
[ "$(kv "$LINE" phase)" = FINISHED ] || { res "  Z: not finished after the restart"; OK=0; }
[ "$(kv "$LINE" done)" = "$ZT" ] || { res "  Z: restored $(kv "$LINE" done) of $ZT"; OK=0; }
NL=$(kv "$LINE" live | tr -d '[]' | tr ',' '\n' | grep -c .); N0=$(echo "$LIVE0" | tr -d '[]' | tr ',' '\n' | grep -c .)
[ "$NL" = $((N0 + ZT)) ] || { res "  Z: live copies $N0 -> $NL (expected +$ZT: none twice)"; OK=0; }
[ -n "$ZD" ] && [ "$ZD" -lt "$ZT" ] 2>/dev/null || res "  Z (info): the kill came after the end ($ZD of $ZT done); resume not exercised"
verdict Z-killed-restore-resumes-without-duplicates $OK
sb jobdismiss

# ---- D (0.2.39): the Drive download is part of the job and resumes after a kill
echo "======== D Drive path (local stand-in): download inside the job, killed mid-way, resumes"
stop_all
sb driverestore --es password "$BAD"
OK=1
[ "$(kv "$LINE" wrong)" = true ] || { res "  D: wrong password not detected on the Drive path"; OK=0; }
# a backup big enough (8 MB of random data in copy slot 0) to be downloaded over several seconds and in
# more than one 1 MiB encryption chunk (the head download stops after the list of copies)
timeout 60 adb shell "run-as $HOST sh -c 'mkdir -p blackbox/data/user/0/$PKG/files && head -c 8000000 /dev/urandom > blackbox/data/user/0/$PKG/files/d-big.bin; ls -l blackbox/data/user/0/$PKG/files/d-big.bin'" 2>&1 | tr -d '\r' | sed 's/^/  D: /' | tee -a $OUT/result.txt
sb backup
res "  D: new backup copies=$(kv "$LINE" copies) newest=$(timeout 30 adb shell "ls -l $DIR" | tr -d '\r' | grep 'hamzad-safe-' | sort -k6,7 | tail -1 | awk '{print $5, $NF}')"
sb state; LIVE0=$(kv "$LINE" live)
LC0=$(wc -l < $OUT/all-logcat.txt 2>/dev/null || echo 0)
sb driverestorebg --es password "$PW" --el throttle 262144
DT=$(kv "$LINE" total); DS=$(kv "$LINE" size); DH=$(kv "$LINE" head)
res "  D: copies=$DT size=$DS head=$DH started=$(kv "$LINE" started) drive=$(kv "$LINE" drive)"
[ "$(kv "$LINE" started)" = true ] && [ "$(kv "$LINE" drive)" = true ] || { res "  D: not started as a Drive job: $LINE"; OK=0; }
sleep 3
sb jobstate; res "  D: before kill $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total) file=$(kv "$LINE" file)"
DF=$(kv "$LINE" file)
P=$(timeout 20 adb shell pidof $HOST | tr -d '\r' | awk '{print $1}')
timeout 20 adb shell "run-as $HOST kill -9 $P" >/dev/null 2>&1 || timeout 20 adb shell "kill -9 $P" >/dev/null 2>&1
sleep 3
res "  D: killed pid $P; now pid=$(timeout 20 adb shell pidof $HOST | tr -d '\r')"
timeout 30 adb shell am start -n $HOST/$CLS.MainActivity >/dev/null 2>&1
# 0.2.43: the backup now carries the slots' Play services data too: wait as long as the throttled download needs
DW=48; [ -n "$DS" ] && [ "$DS" -gt 0 ] 2>/dev/null && DW=$(( DS / 262144 / 5 + 48 ))
res "  D: waiting up to $((DW * 5)) s"
for i in $(seq 1 $DW); do
  sleep 5
  ST=$(tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep "HamzadSafeRestore" | grep -c "finished done=")
  [ "$ST" -ge 1 ] && break
done
sb jobstate
res "  D: end $(kv "$LINE" phase) done=$(kv "$LINE" done)/$(kv "$LINE" total) failed=$(kv "$LINE" failed) live=$(kv "$LINE" live)"
[ "$(kv "$LINE" phase)" = FINISHED ] || { res "  D: not finished after the restart"; OK=0; }
[ "$(kv "$LINE" done)" = "$DT" ] || { res "  D: restored $(kv "$LINE" done) of $DT"; OK=0; }
NL=$(kv "$LINE" live | tr -d '[]' | tr ',' '\n' | grep -c .); N0=$(echo "$LIVE0" | tr -d '[]' | tr ',' '\n' | grep -c .)
[ "$NL" = $((N0 + DT)) ] || { res "  D: live copies $N0 -> $NL (expected +$DT: none twice)"; OK=0; }
OPENS=$(tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep "drive debug open from" | sed 's/.*open from \([0-9]*\) of.*/\1/' | tr '\n' ' ')
res "  D: download requests from byte: $OPENS"
NOPEN=$(echo $OPENS | wc -w)
[ "$NOPEN" -ge 3 ] && res "  D (info) the download continued after the kill (request $NOPEN from byte $(echo $OPENS | awk '{print $NF}'))" || res "  D (info) no request after the kill (download had finished or kill missed)"
tail -n +$LC0 $OUT/all-logcat.txt 2>/dev/null | grep -q "drive download complete" || { res "  D: the job never completed its download (head=$DH of $DS)"; OK=0; }
# resumed by range: at least one request after the head started past byte 0
echo "$OPENS" | tr ' ' '\n' | grep -q '^[1-9]' || { res "  D: no ranged (resumed) request"; OK=0; }
[ -n "$DF" ] && [ -n "$DS" ] && [ "${DF%%/*}" -lt "$DS" ] 2>/dev/null && res "  D (info) killed mid-download (${DF%%/*} of $DS bytes)" || res "  D (info) the kill came after the download (${DF%%/*} of $DS)"
verdict D-drive-download-in-job-resumes $OK
sb jobdismiss

final
