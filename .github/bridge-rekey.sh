#!/usr/bin/env bash
# bridge 0.2.36d (owner 1 Jan 2027): copies whose sign-in key sits in the phone's chip (Hark copies made
# before 0.2.9 use one shared, un-namespaced key there) must move to Tiralta Hamzad signed in.
# apks/host-bridge.apk = this branch, bridge 0.2.36e (com.velora.multiclone vc43; chip-key code of 0.2.36d)
# apks/host-new.apk    = Tiralta Hamzad 0.2.44 (com.tiralta.hamzad vc47, NEWREF)
# apks/host-new45.apk  = Tiralta Hamzad 0.2.45 (vc48, NEW45REF: answers recorded chip operations)
# apks/probe.apk       = smoke probe (NEW45REF): HwTokenProbe keeps a session token under the AES-GCM key
#                        mcsmoke_hwleg, re-encrypts a value every start, "logs in again" when unreadable.
# Cases:
#   L  Hamzad's own process makes mcsmoke_hwleg WITHOUT a namespace (a pre-0.2.9 shared chip key) and one
#      own (namespaced) chip key per copy; the probe copies in slots 0 and 1 both store their session under
#      the shared key (found, not made: hwgen=0); the bridge lists both copies with chip keys        (gate)
#   C  «ضبط کلید» on for slot 0, the copy opened once: its chip operations are recorded             (gate)
#   K  «ساخت دوباره‌ی کلیدهای ورود» for slot 1: its own chip key deleted, the shared key hidden for it;
#      the copy "logs in" once (new key, routed to SOFTWARE), reopens signed in                     (gate)
#   X  slot 0 untouched by slot 1's re-key: its own chip key and the shared key are still on the phone,
#      slot 0 still reads its session with the shared key                                           (gate)
#   B  bridge «پشتیبان امن»: slot 1 hw=false, slot 0 hw=true with recorded operations              (gate)
#   N44 Tiralta Hamzad 0.2.44 restores it: slot 1 opens signed in with no key generation           (gate)
#       (slot 0 there: reported only; 0.2.44 does not read the recorded operations)
#   Z  Tiralta Hamzad 0.2.45 (fresh) restores the same file: slot 0 reads the session it stored under the
#      CHIP key in the old app and the value it re-encrypted last there, with no sign-in and no key
#      generation (answered from the records); its next re-encryption is made by the software key and
#      reads back on the next start; slot 1 as in N44                                               (gate)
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
HOLD=/sdcard/Documents/HamzadHold
PW='Gold-Hamzad-1405'
ALIAS=mcsmoke_hwleg
RESULT=0
adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "API $SDK" | tee $OUT/result.txt
adb logcat -G 16M || true
adb install -r apks/probe.apk 2>&1 | tail -1
adb install -r apks/host-bridge.apk 2>&1 | tail -1
adb shell "rm -rf $DIR $HOLD; mkdir -p $DIR $HOLD" || true
timeout 30 adb shell svc power stayon true >/dev/null 2>&1 || true
timeout 30 adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1 || true

res() { echo "$*" | tee -a $OUT/result.txt; }
verdict() { if [ "$2" = 1 ]; then res "CASE $1 PASS"; else res "CASE $1 FAIL"; RESULT=1; fi; }
info() { if [ "$2" = 1 ]; then res "CASE $1 (info) yes"; else res "CASE $1 (info) no"; fi; }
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
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|hwtok|hwrot|hwrotNew|hwkey|hwgen|hwerr|aid)=[^ ]*' | tr '\n' ' ')"
  [ -n "$ROUTES" ] && echo "$ROUTES" | sed 's/^/    route: /' | tee -a $OUT/result.txt
}
launch() { stop_all; dw launch --ei slot $1; probe_wait; }
hwmark() { timeout 30 adb shell "run-as $1 sh -c 'mkdir -p blackbox/data/user/$2/$PKG/files && echo 1 > blackbox/data/user/$2/$PKG/files/hw-add && echo hwmarked'" 2>&1 | tr -d '\r'; }
tokh() { kv "$PROBE" hwtok | cut -d: -f2; }
toks() { kv "$PROBE" hwtok | cut -d: -f1; }
copyf() { echo "$1" | tr ',' '\n' | tr -d '[]' | grep "^$2:" | head -1; }
final() {
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HzKeyRoute|HamzadKeyMove|KeystoreNs|HamzadSafeBackup|HamzadSafeRestore|MultiCloneBackup|AndroidRuntime|FATAL" $OUT/all-logcat.txt 2>/dev/null | tail -300 > $OUT/keys-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 5200 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- L
echo "======== L shared pre-0.2.9 chip key + own chip keys; both copies store their session under the shared key"
res "  bridge versionCode: $(vcode $OLD)"
OK=1
[ "$(vcode $OLD)" = 43 ] || { res "  L: bridge versionCode $(vcode $OLD) (want 43)"; OK=0; }
sb mklegacy --es alias $ALIAS
[ "$(kv "$LINE" exists)" = true ] || OK=0
sb mklegacy --es alias "hamzad:0:$PKG:mcsmoke_own0"
[ "$(kv "$LINE" exists)" = true ] || OK=0
sb mklegacy --es alias "hamzad:1:$PKG:mcsmoke_own1"
[ "$(kv "$LINE" exists)" = true ] || OK=0
dw prepare; probe_wait
for sl in 0 1; do
  stop_all
  res "  L: slot $sl $(hwmark $OLD $sl)"
  launch $sl
  [ "$(toks)" = new ] && [ "$(kv "$PROBE" hwkey)" = yes ] && [ "$(kv "$PROBE" hwgen)" = 0 ] \
    || { res "  L: slot $sl did not store its session under the shared key"; OK=0; }
  H=$(tokh)
  launch $sl
  [ "$(kv "$PROBE" hwtok)" = "ok:$H" ] || { res "  L: slot $sl session not readable on reopen"; OK=0; }
  eval "H$sl=\$H"
done
[ -n "${H0:-}" ] && [ "${H0:-}" != "${H1:-}" ] || OK=0
sb hwkeys
HW=$(kv "$LINE" copies)
C0=$(copyf "$HW" 0); C1=$(copyf "$HW" 1)
res "  L: slot0 $C0 | slot1 $C1"
echo "$C0" | grep -q "own=1:legacy=$ALIAS:" && echo "$C1" | grep -q "own=1:legacy=$ALIAS:" || { res "  L: chip keys not listed for both copies"; OK=0; }
verdict L-shared-chip-key-in-both-copies $OK

# ---- C
echo "======== C «ضبط کلید» on for slot 0, the copy opened once"
OK=1
sb capture --ei slot 0 --ez on true
[ "$(kv "$LINE" capturing)" = true ] || OK=0
launch 0
[ "$(kv "$PROBE" hwtok)" = "ok:$H0" ] || { res "  C: slot 0 session"; OK=0; }
echo "$ROUTES" | grep -q "capture alias=$ALIAS .*RECORDED" || { res "  C: no recorded chip operation in the log"; OK=0; }
sb hwkeys
C0=$(copyf "$(kv "$LINE" copies)" 0); res "  C: $C0"
REC=$(echo "$C0" | grep -oE 'recorded=[0-9]+' | cut -d= -f2)
[ "${REC:-0}" -ge 2 ] 2>/dev/null || { res "  C: recorded=$REC (want >= 2: session decrypt, value re-encrypt)"; OK=0; }
verdict C-capture-records-chip-operations $OK

# ---- K
echo "======== K «ساخت دوباره‌ی کلیدهای ورود» for slot 1"
OK=1
sb rekey --ei slot 1
[ "$(kv "$LINE" deleted)" = 1 ] && [ "$(kv "$LINE" fullRestore)" = true ] || { res "  K: rekey result"; OK=0; }
[ "$(kv "$LINE" hidden)" -ge 1 ] 2>/dev/null || { res "  K: shared key not hidden"; OK=0; }
sb hwkeys
C1=$(copyf "$(kv "$LINE" copies)" 1); res "  K: after re-key $C1"
echo "$C1" | grep -q "own=0:legacy=-:maybe=false:" && echo "$C1" | grep -q "chip=false" || { res "  K: slot 1 still listed with chip keys"; OK=0; }
launch 1
[ "$(toks)" = relogin ] && [ "$(kv "$PROBE" hwkey)" = no ] && [ "$(kv "$PROBE" hwgen)" = 1 ] \
  || { res "  K: slot 1 must not find the old chip key and log in once (hwtok=$(kv "$PROBE" hwtok) hwkey=$(kv "$PROBE" hwkey))"; OK=0; }
H1B=$(tokh)
echo "$ROUTES" | grep -q "$PKG@1 generateKey alias=$ALIAS -> SOFTWARE" || { res "  K: the new key was not made in software"; OK=0; }
launch 1
[ "$(kv "$PROBE" hwtok)" = "ok:$H1B" ] && [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  K: slot 1 not signed in on reopen"; OK=0; }
verdict K-rekey-one-login-then-software-keys $OK

# ---- X
echo "======== X slot 0 and the shared key untouched by slot 1's re-key"
OK=1
sb hwkeys
AL=$(kv "$LINE" aliases)
echo ",$AL," | grep -q ",$ALIAS," || { res "  X: the shared key was deleted"; OK=0; }
echo ",$AL," | grep -q ",hamzad:0:$PKG:mcsmoke_own0," || { res "  X: slot 0's own chip key was deleted"; OK=0; }
echo ",$AL," | grep -q ",hamzad:1:$PKG:mcsmoke_own1," && { res "  X: slot 1's own chip key still there"; OK=0; }
launch 0
[ "$(kv "$PROBE" hwtok)" = "ok:$H0" ] && [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  X: slot 0 lost its session"; OK=0; }
R0=$(kv "$PROBE" hwrotNew)
res "  X: slot 0 last value written under the chip key: $R0"
verdict X-other-copy-keys-untouched $OK

# ---- B
echo "======== B bridge «پشتیبان امن»"
stop_all
grant
sb setup --es password "$PW" --es hint 'tala'
sb backup
OK=1
[ "$(kv "$LINE" copies)" = 2 ] || OK=0
F=$(timeout 30 adb shell "ls -t $DIR" | tr -d '\r' | grep -m1 '^hamzad-safe-.*\.hmzb$'); res "  B: file=$F"
[ -n "$F" ] || OK=0
timeout 30 adb shell "cp $DIR/$F $HOLD/" >/dev/null 2>&1
sb inspect --es password "$PW"
E=$(kv "$LINE" entries)
res "  B: $E"
echo "$E" | grep -q "$PKG@1:[^,]*:hw=false:hwops=0" || { res "  B: slot 1 must be hw=false after the re-key"; OK=0; }
echo "$E" | grep -qE "$PKG@0:[^,]*:hw=true:hwops=[1-9]" || { res "  B: slot 0 must carry its recorded operations"; OK=0; }
verdict B-backup-flags $OK

# ---- N44
echo "======== N44 Tiralta Hamzad 0.2.44 restores the bridge file"
stop_all
res "  install 0.2.44: $(timeout 180 adb install -r apks/host-new.apk 2>&1 | tr -d '\r' | tail -1) vc=$(vcode $NEW)"
HOST=$NEW
grant
sb inspect --es password "$PW"
res "  N44: format=$(kv "$LINE" format) app=$(kv "$LINE" app)"
sb restore --es password "$PW"
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  N44: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) error=$(kv "$LINE" error)"; OK=0; }
launch 1
[ "$(kv "$PROBE" hwtok)" = "ok:$H1B" ] && [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  N44: re-keyed slot 1 not signed in / made a key"; OK=0; }
verdict N44-rekeyed-copy-signed-in-without-keygen $OK
launch 0
info N44-slot0-without-records-signed-in "$([ "$(kv "$PROBE" hwtok)" = "ok:$H0" ] && echo 1 || echo 0)"
sb keystate
res "  N44 keystate: $(echo "$LINE" | grep -oE 'risks=[^ ]*')"

# ---- Z
echo "======== Z Tiralta Hamzad 0.2.45 (fresh) restores the same file: no sign-in at all"
stop_all
res "  uninstall 0.2.44: $(timeout 120 adb uninstall $NEW 2>&1 | tr -d '\r' | tail -1)"
timeout 30 adb shell "rm -f $DIR/hamzad-safe-*; cp $HOLD/$F $DIR/" >/dev/null 2>&1
res "  Z: folder: $(timeout 30 adb shell ls $DIR | tr -d '\r' | tr '\n' ' ')"
res "  install 0.2.45: $(timeout 180 adb install -r apks/host-new45.apk 2>&1 | tr -d '\r' | tail -1) vc=$(vcode $NEW)"
grant
OK=1
[ "$(vcode $NEW)" = 48 ] || { res "  Z: versionCode $(vcode $NEW) (want 48)"; OK=0; }
sb inspect --es password "$PW"
res "  Z: $(kv "$LINE" entries)"
echo "$(kv "$LINE" entries)" | grep -qE "$PKG@0:[^,]*:hwops=[1-9]" || { res "  Z: 0.2.45 does not see slot 0's records"; OK=0; }
sb restore --es password "$PW"
[ "$(kv "$LINE" restored)" = 2 ] || { res "  Z: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) error=$(kv "$LINE" error)"; OK=0; }
launch 0
[ "$(kv "$PROBE" hwtok)" = "ok:$H0" ] || { res "  Z: slot 0 session from the chip not readable (hwtok=$(kv "$PROBE" hwtok) err=$(kv "$PROBE" hwerr))"; OK=0; }
[ "$(kv "$PROBE" hwrot)" = "ok:$R0" ] || { res "  Z: the value slot 0 re-encrypted last in the old app: hwrot=$(kv "$PROBE" hwrot) want ok:$R0"; OK=0; }
[ "$(kv "$PROBE" hwgen)" = 0 ] && [ "$(kv "$PROBE" hwkey)" = yes ] || { res "  Z: slot 0 made a key / found none"; OK=0; }
echo "$ROUTES" | grep -q "$PKG@0 replay alias=$ALIAS" || { res "  Z: no answer from the records in the log"; OK=0; }
RN=$(kv "$PROBE" hwrotNew)
verdict Z-zero-login-from-recorded-chip-operations $OK
OK=1
launch 0
[ "$(kv "$PROBE" hwtok)" = "ok:$H0" ] && [ "$(kv "$PROBE" hwrot)" = "ok:$RN" ] && [ "$(kv "$PROBE" hwgen)" = 0 ] \
  || { res "  Z2: after the software key took over: hwtok=$(kv "$PROBE" hwtok) hwrot=$(kv "$PROBE" hwrot) want ok:$RN"; OK=0; }
verdict Z2-software-key-takes-over-new-writes $OK
OK=1
launch 1
[ "$(kv "$PROBE" hwtok)" = "ok:$H1B" ] && [ "$(kv "$PROBE" hwgen)" = 0 ] || { res "  Z3: re-keyed slot 1 in 0.2.45"; OK=0; }
verdict Z3-rekeyed-copy-in-0.2.45 $OK
sb keystate
res "  Z keystate: $(echo "$LINE" | grep -oE 'risks=[^ ]*')"

final
