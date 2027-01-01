#!/usr/bin/env bash
# 0.2.44 cross-device restore proof (workflow restore-proof.yml; not a build.yml gate).
# Owner 31 Dec: a backup must move to ANOTHER phone with only Hamzad's own backup key: same data,
# same software keys, same per-copy identity (the copy's ANDROID_ID, not the new phone's), the
# slot's Google services; Hamzad saves and finds the file by itself (Documents/Hamzad).
# MODE=A (phone A, API 35): copies + logins + vault values + stand-in Google sign-in, a GENERATED
#   «کلید پشتیبان» (copied to the clipboard as sensitive), backup to Documents/Hamzad with no folder
#   picked, auto-discovery, wrong key refused, tampered file refused, nothing readable in the raw
#   file. Leaves out-xdev/ (the file + expected values) for MODE=B.
# MODE=B (phone B: another emulator, API 37, another device profile, fresh install = another
#   Hamzad master key, another real ANDROID_ID, probe app v2): the file copied into Documents/Hamzad,
#   Hamzad finds it by itself, wrong key refused, the key pasted lower-case with spaces and dashes
#   restores everything, and every value is the same as on phone A.
set -u
MODE=${MODE:-A}
OUT=smoke-out; mkdir -p $OUT
XD=out-xdev; mkdir -p $XD
. "$(dirname "$0")/adb-retry.sh"
. "$(dirname "$0")/google-standin.sh"
export ADB_RETRY_LOG=$OUT/adb-retries.txt; : > $ADB_RETRY_LOG
adb_retry_install "${RUNNER_TEMP:-/tmp}/adb-retry-bin"
PKG=com.velora.mcsmoke
HOST=com.tiralta.hamzad
CLS=com.velora.multiclone
AUTO=/sdcard/Documents/Hamzad
RESULT=0
adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "MODE $MODE API $SDK model $(adb shell getprop ro.product.model | tr -d '\r')" | tee $OUT/result.txt
adb logcat -G 16M || true
res() { echo "$*" | tee -a $OUT/result.txt; }
verdict() { if [ "$2" = 1 ]; then res "CASE $1 PASS"; else res "CASE $1 FAIL"; RESULT=1; fi; }
kv() { echo "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed "s/^ *$2=//"; }
stop_all() { timeout 30 adb shell am force-stop $HOST >/dev/null 2>&1; timeout 30 adb shell am force-stop $PKG >/dev/null 2>&1; sleep 3; }
grant() {
  timeout 30 adb shell appops set --uid $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 \
    || timeout 30 adb shell appops set $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1
}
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
  res "  $(echo "$LINE" | sed -E 's/key=[A-Z0-9-]+/key=<hidden>/' | cut -c1-900)"
}
dw() { step DeleteWipeSmokeActivity DWSMOKE "$@"; }
sbx() { step SafeBackupSmokeActivity SAFESMOKE "$@"; }   # no --es dir: Hamzad's own place
PROBE=""
probe_wait() {
  PROBE=""
  for i in $(seq 1 30); do
    PROBE=$(timeout 30 adb logcat -d -s MCSMOKE:I 2>/dev/null | grep "TARGET_STARTED" | tail -1)
    [ -n "$PROBE" ] && break
    sleep 3
  done
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|login|acct|acctPw|gacct|gacctOk|gacctAdded|aid|bound|vault|vaultSum|vaultAdded)=[^ ]*' | tr '\n' ' ')"
}
tok() { kv "$PROBE" login | sed -n 's/^prefs:\([0-9a-f]*\),.*/\1/p'; }
vfield() { kv "$PROBE" vault | tr ',' '\n' | grep "^$1:" | cut -d: -f2-; }
vmark() { timeout 30 adb shell "run-as $HOST sh -c 'mkdir -p blackbox/data/user/$1/$PKG/files && echo 1 > blackbox/data/user/$1/$PKG/files/vault-add && echo vmarked'" 2>&1 | tr -d '\r'; }
final() {
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HamzadSafeBackup|HamzadSafeRestore|HamzadBackup|HzKeyRoute|AndroidRuntime|FATAL" $OUT/all-logcat.txt | tail -120 > $OUT/backup-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 3300 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )
timeout 30 adb shell svc power stayon true >/dev/null 2>&1 || true
timeout 30 adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1 || true
# 0.2.48 (audit): the phone A A1/A2 and phone B B3/B4 flakes ("auth:FAIL:not_authenticated", "clipboard
# clip=no") are the emulator's lock screen, not app code: IKeystoreServiceProxy.phoneLocked() is
# KeyguardManager.isDeviceLocked(), and Android lets only the focused app read the clipboard. The boot
# keyguard was never dismissed before the PIN was set (run 53163817369: isKeyguardShowing=true), so it
# became a PIN lock screen. Now: dismiss the boot keyguard first, then set the PIN; before each phase
# that needs an unlocked phone, wake, show the bouncer, type the PIN, and check (3 tries, logged).
keyguard_up() { timeout 20 adb shell dumpsys window 2>/dev/null | grep -qE "mKeyguardShowing=true|isKeyguardShowing=true|mShowingLockscreen=true"; }
unlock_phone() {
  local i
  for i in 1 2 3; do
    timeout 20 adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
    keyguard_up || break
    timeout 20 adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
    timeout 20 adb shell input keyevent 82 >/dev/null 2>&1 || true
    sleep 2
    if [ "${PIN_SET:-0}" = 1 ]; then
      timeout 20 adb shell input text 1234 >/dev/null 2>&1 || true
      timeout 20 adb shell input keyevent 66 >/dev/null 2>&1 || true
      sleep 3
    fi
  done
  if keyguard_up; then res "  unlock ($1): lock screen STILL showing after 3 tries"; else res "  unlock ($1): unlocked"; fi
}
PIN_SET=0
unlock_phone boot
res "  PIN: $(timeout 30 adb shell locksettings set-pin 1234 2>&1 | tr -d '\r' | head -1)"
PIN_SET=1
unlock_phone start

if [ "$MODE" = A ]; then
  adb install -r apks/probe.apk 2>&1 | tail -1
  adb install -r apks/host.apk 2>&1 | tail -1
  timeout 30 adb shell "rm -rf $AUTO" || true
  echo "======== A1 copies, logins, vault, stand-in Google sign-in"
unlock_phone A1
  dw prepare; probe_wait
  TOK0=$(tok); AID0=$(kv "$PROBE" aid); FID0=$(kv "$PROBE" fid); IID0=$(kv "$PROBE" iid); UUID0=$(kv "$PROBE" uuid)
  stop_all; dw launch --ei slot 1; probe_wait
  TOK1=$(tok); AID1=$(kv "$PROBE" aid); FID1=$(kv "$PROBE" fid); IID1=$(kv "$PROBE" iid); UUID1=$(kv "$PROBE" uuid)
  res "  A1: install ids slot0 fid=$FID0 iid=$IID0 uuid=$UUID0  slot1 fid=$FID1 iid=$IID1 uuid=$UUID1"
  stop_all; res "  G: $(gs_mark $HOST 0)"; dw launch --ei slot 0; probe_wait
  GT=gs$(date +%s%N | sha256sum | head -c 16)
  res "  G: added=$(kv "$PROBE" gacctAdded) write: $(gs_write $HOST 0 $GT)"
  OK=1
  for sl in 0 1; do
    stop_all; res "  V: slot $sl $(vmark $sl)"; dw launch --ei slot $sl; probe_wait
    stop_all; dw launch --ei slot $sl; probe_wait
    eval "VSUM$sl=$(kv "$PROBE" vaultSum)"
    # Android/media: reported, not gated (bridge ea732d6 same); 0.2.44 File.exists hook should make it ok
    res "  A1: slot $sl media (reported, not gated): $(vfield media) dir=$(kv "$PROBE" mediaDir)"
    for f in att auth web de nb; do case "$(vfield $f)" in ok*) ;; *) res "  A1: slot $sl $f=$(vfield $f)"; OK=0;; esac; done
  done
  stop_all; dw launch --ei slot 0; probe_wait
  [ "$(kv "$PROBE" gacctOk)" = ok ] || { res "  A1: stand-in Google account gacctOk=$(kv "$PROBE" gacctOk)"; OK=0; }
  [ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$AID0" != "$AID1" ] || OK=0
  grep "HzKeyRoute" $OUT/all-logcat.txt | sed 's/^.*HzKeyRoute *: //' | sort -u | tee $OUT/keyroutes.txt | sed 's/^/    /' | head -12 | tee -a $OUT/result.txt
  grep -q "alias=mcsmoke_att -> SOFTWARE" $OUT/keyroutes.txt && grep -q "alias=mcsmoke_auth -> SOFTWARE" $OUT/keyroutes.txt || { res "  A1: attestation / lock-bound key not in software"; OK=0; }
  verdict A1-prepare $OK

  echo "======== A2 generated key, sensitive clipboard, automatic place"
  stop_all
  # Android lets only the focused app (unlocked phone) read the clipboard: run 53182014119 attempt 1
  # had clip=no with no unlock between A1 and A2.
  unlock_phone A2
  sbx genkey
  KEY=$(kv "$LINE" key)
  OK=1
  echo "$KEY" | grep -qE '^([2-9A-HJKMNP-Z]{5}-){4}[2-9A-HJKMNP-Z]{5}$' || { res "  A2: key format"; OK=0; }
  [ "$(kv "$LINE" clip)" = ok ] && [ "$(kv "$LINE" sensitive)" = true ] || { res "  A2: clipboard clip=$(kv "$LINE" clip) sensitive=$(kv "$LINE" sensitive)"; OK=0; }
  [ "$(kv "$LINE" confirmLast)" = true ] || OK=0
  sbx autoplace
  [ "$(kv "$LINE" place)" = AutoFolderPlace ] || { res "  A2: place=$(kv "$LINE" place)"; OK=0; }
  [ "$(kv "$LINE" ready)" = true ] || { res "  A2: automatic backup not ready without a picked folder"; OK=0; }
  verdict A2-generated-key-and-auto-place $OK

  echo "======== A3 backup saved by Hamzad itself + found again"
  sbx backup
  OK=1
  [ "$(kv "$LINE" copies)" = 2 ] || OK=0
  echo "$(kv "$LINE" written)" | grep -q PHONE || { res "  A3: not written to the phone"; OK=0; }
  F=$(timeout 30 adb shell "ls $AUTO" 2>/dev/null | tr -d '\r' | grep -m1 '^hamzad-safe-.*\.hmzb$')
  res "  A3: $AUTO: $F"
  [ -n "$F" ] || OK=0
  sbx list
  [ "$(kv "$LINE" found)" -ge 1 ] 2>/dev/null || { res "  A3: Hamzad did not find its own backup"; OK=0; }
  verdict A3-auto-save-and-discover-same-phone $OK

  echo "======== A4 raw file: sealed, nothing readable; wrong key and tampering refused"
  timeout 120 adb pull "$AUTO/$F" $XD/backup.hmzb >/dev/null 2>&1
  OK=1
  [ "$(head -c 4 $XD/backup.hmzb)" = HMZS ] || { res "  A4: not sealed"; OK=0; }
  LEAK=$(python3 - "$XD/backup.hmzb" "$TOK0" "$TOK1" "$AID0" "$AID1" "$KEY" "$(echo $KEY | tr -d -)" "$PKG" "com.google.android.gms" "smoke@hamzad" "$GT" "manifest.json" "HMZB" <<'PY'
import sys
data = open(sys.argv[1], "rb").read()
for s in sys.argv[2:]:
    if s and (s.encode() in data or s.encode("utf-16-le") in data):
        print(s[:6] + "...")
PY
)
  [ -z "$LEAK" ] || { res "  A4: READABLE in the file: $LEAK"; OK=0; }
  WRONG=$(python3 -c "import random;a='23456789ABCDEFGHJKMNPQRSTUVWXYZ';print('-'.join(''.join(random.choice(a) for _ in range(5)) for _ in range(5)))")
  sbx restore --es password "$WRONG"
  [ "$(kv "$LINE" wrong)" = true ] || { res "  A4: a wrong key was not refused"; OK=0; }
  # 0.2.47 (owner: a tampered file must be refused the same way every time; run 53149088229: a flip in the
  # middle restored 1 of 2 copies): one flipped byte at a quarter, the middle and three quarters of the file
  # (inside copy 1, copy 2 and the Google services data): nothing restored, the reason is «damaged», no new
  # copy, the phone's copies unchanged
  sbx fp; FPA4=$(kv "$LINE" fp)
  timeout 30 adb shell "mkdir -p /sdcard/Documents/HamzadTamper" >/dev/null 2>&1
  grant
  for pos in 25 50 75; do
    python3 - $XD/backup.hmzb /tmp/tampered.hmzb $pos <<'PY'
import sys
b = bytearray(open(sys.argv[1], "rb").read()); i = len(b) * int(sys.argv[3]) // 100; b[i] ^= 0x20; open(sys.argv[2], "wb").write(b)
PY
    timeout 30 adb shell "rm -f /sdcard/Documents/HamzadTamper/*" >/dev/null 2>&1
    timeout 60 adb push /tmp/tampered.hmzb "/sdcard/Documents/HamzadTamper/$F" >/dev/null 2>&1
    step SafeBackupSmokeActivity SAFESMOKE restore --es password "$KEY" --es dir /sdcard/Documents/HamzadTamper
    R=$(kv "$LINE" restored)
    res "  A4: flip at $pos%: restored=$R errors=$(kv "$LINE" errors) error=$(kv "$LINE" error) live=$(kv "$LINE" live)"
    if [ -n "$(kv "$LINE" error)" ]; then
      # Refused before any copy with the «damaged» message (BackupService.Msg.DAMAGED): a small file
      # (copies' Google services not yet grown, run 53182014119 attempt 2: 25 KB instead of 22 MB) has
      # every flip inside the header / first sealed chunks. Nothing restored; the copies are checked by fp below.
      echo "$(kv "$LINE" error)" | grep -q "خراب" || { res "  A4: tampered file ($pos%) refused, but not as damaged: $(kv "$LINE" error)"; OK=0; }
    else
      [ "${R:-0}" = 0 ] || { res "  A4: tampered file ($pos%) restored $R copies"; OK=0; }
      echo "$(kv "$LINE" errors)" | grep -qE "^\[(damaged|open)\]$" || { res "  A4: tampered file ($pos%) not refused as damaged: $(kv "$LINE" errors)"; OK=0; }
      [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  A4: tampered file ($pos%) changed the copies: live=$(kv "$LINE" live)"; OK=0; }
    fi
  done
  sbx fp; [ "$(kv "$LINE" fp)" = "$FPA4" ] || { res "  A4: the phone's copies changed after the tampered restores"; OK=0; }
  sbx autoplace
  verdict A4-encrypted-wrong-key-and-tamper-refused $OK

  cat > $XD/expected.env <<EOF2
KEY='$KEY'
TOK0='$TOK0'
TOK1='$TOK1'
AID0='$AID0'
AID1='$AID1'
FID0='$FID0'
FID1='$FID1'
IID0='$IID0'
IID1='$IID1'
UUID0='$UUID0'
UUID1='$UUID1'
VSUM0='$VSUM0'
VSUM1='$VSUM1'
GT='$GT'
FNAME='$F'
EOF2
  final
fi

# ---- MODE B: another phone
. $XD/expected.env
adb install -r apks/probe-v2.apk 2>&1 | tail -1
adb install -r apks/host.apk 2>&1 | tail -1
echo "======== B1 the file copied to phone B's Documents/Hamzad; Hamzad finds it by itself"
REAL_AID=$(timeout 30 adb shell settings get secure android_id | tr -d '\r')
res "  B: phone B's own ANDROID_ID=$REAL_AID (copies had $AID0 / $AID1 on phone A)"
timeout 30 adb shell "mkdir -p $AUTO" >/dev/null 2>&1
timeout 120 adb push $XD/backup.hmzb "$AUTO/$FNAME" 2>&1 | tail -1
grant
sbx autoplace
OK=1
[ "$(kv "$LINE" place)" = AutoFolderPlace ] && [ "$(kv "$LINE" folderExists)" = true ] || OK=0
sbx list
[ "$(kv "$LINE" found)" = 1 ] || { res "  B1: found=$(kv "$LINE" found)"; OK=0; }
sbx probe
[ "$(kv "$LINE" found)" -ge 1 ] 2>/dev/null && [ "$(kv "$LINE" offer)" = true ] || { res "  B1: first-run offer found=$(kv "$LINE" found) offer=$(kv "$LINE" offer)"; OK=0; }
verdict B1-auto-discover-on-another-phone $OK

echo "======== B2 wrong key refused, pasted key (lower case, spaces, dashes) restores"
OK=1
sbx restore --es password "$(echo "$KEY" | tr 'A-Z' 'a-z' | sed 's/.$/2/')"
[ "$(kv "$LINE" wrong)" = true ] || { res "  B2: a wrong key was not refused"; OK=0; }
MANGLED=" $(echo "$KEY" | tr 'A-Z' 'a-z' | sed 's/-/ - /g') "
# adb shell joins the arguments into one device-shell line: quote the pasted key so its spaces stay inside
# the extra (unquoted, am got "-" as an option and never started the activity: run 53028959041 phone B)
sbx restore --es password "'$MANGLED'"
KLINE=$LINE
[ "$(kv "$LINE" restored)" = 2 ] || { res "  B2: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) error=$(kv "$LINE" error)"; OK=0; }
echo "$(kv "$KLINE" google)" | grep -q "0>0_ok" || { res "  B2: Google services of slot 0 not restored: $(kv "$KLINE" google)"; OK=0; }
verdict B2-key-only-restore $OK

echo "======== B3 everything identical to phone A"
unlock_phone B3
OK=1
GD=$(gs_read $HOST 0); GA=$(gs_aid $HOST 0)
for sl in 0 1; do
  eval "WT=\$TOK$sl; WA=\$AID$sl; WS=\$VSUM$sl"
  stop_all; dw launch --ei slot $sl; probe_wait
  [ "$(tok)" = "$WT" ] || { res "  B3: slot $sl token $(tok) want $WT"; OK=0; }
  [ "$(kv "$PROBE" aid)" = "$WA" ] || { res "  B3: slot $sl ANDROID_ID $(kv "$PROBE" aid) want $WA"; OK=0; }
  [ "$(kv "$PROBE" aid)" != "$REAL_AID" ] || { res "  B3: slot $sl took phone B's ANDROID_ID"; OK=0; }
  [ "$(kv "$PROBE" bound)" = ok ] || { res "  B3: slot $sl bound=$(kv "$PROBE" bound)"; OK=0; }
  [ "$(kv "$PROBE" acctPw)" = ok ] || { res "  B3: slot $sl account acctPw=$(kv "$PROBE" acctPw)"; OK=0; }
  [ "$(kv "$PROBE" vaultSum)" = "$WS" ] || { res "  B3: slot $sl vault $(kv "$PROBE" vaultSum) want $WS"; OK=0; }
  res "  B3: slot $sl media (reported, not gated): $(vfield media) dir=$(kv "$PROBE" mediaDir)"
  for f in att auth web de nb; do case "$(vfield $f)" in ok*) ;; *) res "  B3: slot $sl $f=$(vfield $f)"; OK=0;; esac; done
  if [ $sl = 0 ]; then
    [ "$(kv "$PROBE" gacct)" = 1 ] && [ "$(kv "$PROBE" gacctOk)" = ok ] || { res "  B3: stand-in Google account gacct=$(kv "$PROBE" gacct) ok=$(kv "$PROBE" gacctOk)"; OK=0; }
  fi
done
res "  B3: Play services data $GD (want $GT x3, no app_chimera), Play services ANDROID_ID $GA (want $AID0)"
[ "$GD" = "$GT,$GT,$GT,-" ] || OK=0
[ "$GA" = "$AID0" ] || OK=0
sbx keystate
res "  B3: $(echo "$LINE" | cut -c1-700)"
verdict B3-same-data-keys-identity-google-on-another-phone $OK

# 0.2.46 (owner: restored copies must look like the same install to their apps on a new phone): the
# copy's ANDROID_ID and the install ids apps keep in their own data (Firebase-installations-like FID,
# Instance-ID-like id, an app UUID) read the same on phone B as on phone A; none of them is phone B's
echo "======== B3b same ANDROID_ID and install ids on another phone"
OK=1
for sl in 0 1; do
  eval "WA=\$AID$sl; WF=\$FID$sl; WI=\$IID$sl; WU=\$UUID$sl"
  stop_all; dw launch --ei slot $sl; probe_wait
  res "  B3b: slot $sl aid=$(kv "$PROBE" aid) (A $WA, phone B $REAL_AID) fid=$(kv "$PROBE" fid) (A $WF) iid=$(kv "$PROBE" iid) (A $WI) uuid=$(kv "$PROBE" uuid) (A $WU)"
  [ -n "$WF" ] && [ -n "$WI" ] && [ -n "$WU" ] || { res "  B3b: phone A values missing"; OK=0; }
  [ "$(kv "$PROBE" aid)" = "$WA" ] && [ "$(kv "$PROBE" aid)" != "$REAL_AID" ] || OK=0
  [ "$(kv "$PROBE" fid)" = "$WF" ] && [ "$(kv "$PROBE" iid)" = "$WI" ] && [ "$(kv "$PROBE" uuid)" = "$WU" ] || OK=0
done
[ "$FID0" != "$FID1" ] || { res "  B3b: both copies had the same install id on phone A"; OK=0; }
verdict B3b-same-android-id-and-install-ids-on-another-phone $OK

echo "======== B4 nothing changes later: engine killed, Hamzad updated, phone app updated, copies relaunched"
unlock_phone B4
OK=1
KS1=$(echo "$LINE" | grep -oE "$PKG@[01]_softKeys=[0-9]+" | sort | tr '\n' ' ')
snap() { timeout 120 adb shell "run-as $HOST sh -c 'cd blackbox && for s in 0 1; do echo slot\$s; cat keystore/\$s/$PKG/android_id 2>/dev/null; echo; for f in data/user/\$s/$PKG/shared_prefs/mail_login.xml data/user/\$s/$PKG/files/session.txt data/user/\$s/$PKG/files/bound-session.bin data/user/\$s/$PKG/files/bound-aid.txt data/user/\$s/$PKG/files/auth-session.bin data/user/\$s/$PKG/files/att-pub.txt data/user/\$s/$PKG/files/acct-expected data/user/\$s/$PKG/app_webview/Default/Cookies data/user/\$s/$PKG/app_chrome/Default/History data/user/\$s/$PKG/no_backup/nb-token.txt data/user_de/\$s/$PKG/shared_prefs/de_login.xml; do md5sum \$f 2>/dev/null || echo missing \$f; done; done'" 2>/dev/null | tr -d '\r'; }
stop_all; S1=$(snap)
for round in kill update phoneapp; do
  case $round in
    kill) P=$(timeout 30 adb shell pidof $HOST:black | tr -d '\r'); [ -n "$P" ] && timeout 20 adb shell "run-as $HOST kill -9 $P" >/dev/null 2>&1; timeout 30 adb shell am force-stop $HOST ;;
    update) res "  B4: reinstall Hamzad over itself: $(timeout 240 adb install -r apks/host.apk 2>&1 | tr -d '\r' | tail -1)" ;;
    phoneapp) res "  B4: phone app updated: $(timeout 120 adb install -r apks/probe-v2.apk 2>&1 | tr -d '\r' | tail -1)" ;;
  esac
  sleep 5
  unlock_phone B4-$round
  for sl in 0 1; do
    eval "WT=\$TOK$sl; WA=\$AID$sl; WS=\$VSUM$sl"
    stop_all; dw launch --ei slot $sl; probe_wait
    [ "$(tok)" = "$WT" ] && [ "$(kv "$PROBE" aid)" = "$WA" ] && [ "$(kv "$PROBE" bound)" = ok ] && [ "$(kv "$PROBE" vaultSum)" = "$WS" ] \
      || { res "  B4: after $round slot $sl changed: token=$(tok) aid=$(kv "$PROBE" aid) bound=$(kv "$PROBE" bound) vault=$(kv "$PROBE" vaultSum)"; OK=0; }
  done
done
stop_all; S2=$(snap)
[ "$S1" = "$S2" ] || { res "  B4: copy files / identity changed: $(diff <(echo "$S1") <(echo "$S2") | head -8 | tr '\n' ' ')"; OK=0; }
sbx keystate
KS2=$(echo "$LINE" | grep -oE "$PKG@[01]_softKeys=[0-9]+" | sort | tr '\n' ' ')
res "  B4: software keys before $KS1 after $KS2"
[ "$KS1" = "$KS2" ] || OK=0
verdict B4-stable-after-engine-kill-and-updates $OK
final
