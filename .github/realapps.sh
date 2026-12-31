#!/usr/bin/env bash
# 0.2.44 real apps in copies, backed up in the OLD app (bridge 0.2.36c, com.velora.multiclone) and
# restored into Tiralta Hamzad 0.2.44 (com.tiralta.hamzad) on a Google Play emulator image
# (workflow restore-proof.yml, job realapps; reported per app, diagnostic). Owner 31 Dec: Chrome came
# back without its data, Hark copies signed out; check what really moves for real apps:
#   - every keystore key a copy makes, with its parameters and routing (HzKeyRoute log)
#   - each copy's files (data incl. no_backup, user_de, Android/data, Android/media), by path + md5,
#     before the backup (old app, copies stopped) and after the restore (new app, before the copy runs)
#   - its software keys (count) and its identity (ANDROID_ID file) before and after
#   - Chrome: the restored copy opens again and still has its history (example.com)
# No real sign-in on CI: "same state after restore" is the proof; what would still force a sign-in is
# listed per app (keys routed to the real keystore = in the phone's chip).
set -u
OUT=smoke-out; mkdir -p $OUT
OLD=com.velora.multiclone
NEW=com.tiralta.hamzad
CLS=com.velora.multiclone
HOST=$OLD
DIR=/sdcard/Documents/HamzadSmoke
PW='Gold-Hamzad-1405'
CH=com.android.chrome
res() { echo "$*" | tee -a $OUT/result.txt; }
kv() { echo "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed "s/^ *$2=//"; }
shot() { timeout 30 adb shell screencap -p /sdcard/shot.png >/dev/null 2>&1 && timeout 30 adb pull /sdcard/shot.png "$1" >/dev/null 2>&1 || true; }
dump() { timeout 40 adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; timeout 30 adb pull /sdcard/ui.xml "$1" >/dev/null 2>&1 || : > "$1"; }
grant() { timeout 30 adb shell appops set --uid $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || timeout 30 adb shell appops set $HOST MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1; }
LINE=""
sb() {
  local st=$1; shift
  adb logcat -c >/dev/null 2>&1 || true
  timeout 30 adb shell am start -f 0x18000000 -n $HOST/$CLS.SafeBackupSmokeActivity --es pkg $CH --es step $st --es dir $DIR "$@" >/dev/null 2>&1
  LINE=""
  for i in $(seq 1 200); do
    LINE=$(timeout 30 adb logcat -d -s MCSMOKE:I 2>/dev/null | grep "SAFESMOKE step=$st" | tail -1 | sed "s/^.*SAFESMOKE /SAFESMOKE /")
    [ -n "$LINE" ] && break
    sleep 3
  done
  res "  [$HOST] $(echo "$LINE" | cut -c1-1500)"
}
fre() {
  for i in $(seq 1 10); do
    dump $OUT/fre.xml; hit=""
    for t in "Stay signed out" "Use without an account" "No thanks" "No, thanks" "Skip" "Accept &amp; continue" "Accept & continue" "Continue as guest" "Got it" "Not now" "Wait" "Continue" "Allow" "OK" "AGREE AND CONTINUE" "Agree and continue"; do
      b=$(grep -oE "text=\"$t\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" $OUT/fre.xml | head -1 | grep -oE "\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]")
      if [ -n "$b" ]; then hit="$t"; break; fi
    done
    [ -z "$hit" ] && return 0
    set -- $(echo "$b" | tr '[],' '   ')
    timeout 20 adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 )); sleep 5
  done
}
open_copy() { # open_copy <pkg> [url]
  if [ -n "${2:-}" ]; then timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $1 --es url "$2" >/dev/null 2>&1
  else timeout 30 adb shell am start -n $HOST/$CLS.SmokeActivity --es pkg $1 >/dev/null 2>&1; fi
}
# digest <host> <pkg> <slot> <file> : "part path md5" of every carried file (same rules as the backup)
DG=$(mktemp)
cat > $DG <<'SH'
pkg=$1; slot=$2
for part in "data/user/$slot/$pkg:data" "data/user_de/$slot/$pkg:de"; do
  d=blackbox/${part%%:*}; p=${part##*:}
  [ -d "$d" ] || continue
  ( cd "$d" && find . -type f ! -path './cache/*' ! -path './code_cache/*' ! -path './lib/*' ! -path './app_chimera/*' -exec md5sum {} + 2>/dev/null ) |
    while read m f; do echo "$p ${f#./} $m"; done
done
SH
digest() { timeout 300 adb shell run-as $1 sh -s $2 $3 < $DG 2>/dev/null | tr -d '\r' | sort > "$4"; }
identity() { timeout 30 adb shell "run-as $1 sh -c 'cat blackbox/keystore/$3/$2/android_id 2>/dev/null || echo -'" 2>/dev/null | tr -d '\r' | head -1; }
routes() { timeout 30 adb shell "run-as $1 sh -c 'cat blackbox/keystore/$3/$2/routes.txt 2>/dev/null'" 2>/dev/null | tr -d '\r'; }

adb wait-for-device
SDK=$(adb shell getprop ro.build.version.sdk | tr -d '\r'); echo "API $SDK" | tee $OUT/result.txt
adb logcat -G 16M || true
( timeout 5000 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )
timeout 30 adb shell svc power stayon true >/dev/null 2>&1 || true
timeout 240 adb install -r -g apks/host-bridge.apk | tail -1
APPS=""
if timeout 30 adb shell pm path $CH | grep -q package; then APPS="$APPS $CH"; else res "Chrome: not on this image (skipped)"; fi
if [ -f apks/whatsapp.apk ]; then
  r=$(timeout 600 adb install -r -g apks/whatsapp.apk 2>&1 | tr -d '\r' | tail -1); res "WhatsApp install: $r"
  echo "$r" | grep -q Success && APPS="$APPS com.whatsapp"
else res "WhatsApp: no verified APK (skipped)"; fi
for p in com.hark.android com.atomicmail com.facebook.aura; do res "$p: no official APK source reachable from CI (skipped; covered by the probe's same key types)"; done
rm -f /tmp/stop
adb shell "rm -rf $DIR; mkdir -p $DIR"

echo "======== 1 old app: open each real app in a copy"
for p in $APPS; do
  if [ $p = $CH ]; then
    open_copy $CH https://example.com; sleep 15; fre; sleep 10; fre
    open_copy $CH "https://www.google.com/search?q=tiralta+hamzad"; sleep 20; fre
    open_copy $CH https://example.com; sleep 20; fre
  else
    open_copy $p; sleep 30; fre; sleep 20
  fi
  shot $OUT/old-$p.png
done
sleep 10
timeout 30 adb shell am force-stop $OLD; sleep 5
SLOTS=$(timeout 30 adb shell "run-as $OLD sh -c 'ls blackbox/data/user'" | tr -d '\r' | tr '\n' ' ')
res "  slots in the old app: $SLOTS"
SVC="com.google.android.gms com.android.vending com.google.android.gsf"
for p in $APPS $SVC; do
  digest $OLD $p 0 $OUT/before-$p.txt
  res "  before $p: files=$(wc -l < $OUT/before-$p.txt) id=$(identity $OLD $p 0)"
  routes $OLD $p 0 > $OUT/routes-$p.txt
done
grep "HzKeyRoute" $OUT/all-logcat.txt | sed 's/^.*HzKeyRoute *: //' | sort -u > $OUT/keyroutes.txt
res "  key generations seen: $(wc -l < $OUT/keyroutes.txt)"
sed 's/^/    /' $OUT/keyroutes.txt | head -60 | tee -a $OUT/result.txt

echo "======== 2 old app backup"
grant
sb setup --es password "$PW"
sb backup
sb inspect --es password "$PW"
INSPECT=$LINE

echo "======== 3 new app restores (copies not started before the check)"
timeout 240 adb install -r -g apks/host-new.apk | tail -1
HOST=$NEW
grant
sb restore --es password "$PW"
timeout 30 adb shell am force-stop $NEW; sleep 5
for p in $APPS $SVC; do
  digest $NEW $p 0 $OUT/after-$p.txt
  B=$(wc -l < $OUT/before-$p.txt); A=$(wc -l < $OUT/after-$p.txt)
  MISS=$(comm -23 <(cut -d' ' -f1,2 $OUT/before-$p.txt) <(cut -d' ' -f1,2 $OUT/after-$p.txt) | wc -l)
  CHG=$(comm -23 $OUT/before-$p.txt $OUT/after-$p.txt | wc -l)
  IDB=$(identity $OLD $p 0); IDA=$(identity $NEW $p 0)
  REAL=$(grep -c "	REAL" $OUT/routes-$p.txt 2>/dev/null || true)
  SOFT=$(grep -c "	SOFTWARE" $OUT/routes-$p.txt 2>/dev/null || true)
  ENTRY=$(echo "$INSPECT" | grep -oE "$p@0:[^,]*" | head -1)
  V=SAME; [ "$MISS" = 0 ] && [ "$CHG" = 0 ] && [ "$B" -gt 0 ] || V=DIFF
  [ "$IDB" = "$IDA" ] || V="$V id:$IDB->$IDA"
  res "APP $p: files before=$B after=$A missing=$MISS changed=$CHG -> $V | identity same=$([ "$IDB" = "$IDA" ] && echo yes || echo no) | new keys soft=$SOFT real=$REAL | manifest $ENTRY"
  [ "$REAL" -gt 0 ] 2>/dev/null && grep "	REAL" $OUT/routes-$p.txt | sed "s/^/    would need a sign-in after a move ($p): /" | tee -a $OUT/result.txt
  comm -23 $OUT/before-$p.txt $OUT/after-$p.txt | head -20 > $OUT/diff-$p.txt
done

echo "======== 4 restored Chrome copy opens with its history"
if echo "$APPS" | grep -q $CH; then
  H=$(timeout 30 adb shell "run-as $NEW sh -c 'grep -c example.com blackbox/data/user/0/$CH/app_chrome/Default/History 2>/dev/null || echo 0'" | tr -d '\r')
  res "  Chrome history mentions example.com (restored, before start): $H"
  open_copy $CH; sleep 25; fre; shot $OUT/new-chrome.png; dump $OUT/new-chrome.xml
  if grep -q 'signin_fre\|fre_pager' $OUT/new-chrome.xml; then res "  Chrome restored copy: FIRST-RUN screen again (data not taken)"; else res "  Chrome restored copy: opens without the first-run screen"; fi
fi
sb keystate
echo "======== result"; cat $OUT/result.txt
exit 0
