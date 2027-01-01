#!/usr/bin/env bash
# 0.2.46 restore into the copies already on the phone (.github/workflows/delete-wipe.yml, job restorematch).
# Owner 1 Jan 2027: «توی نسخه جدید، برنامه‌های قبلی رو پاک نکردم و بازیابی رو زدم؛ در حالی که باید اطلاعات
# رو روی کلون‌هایی که داریم بیاره، براشون کلون جدید ایجاد کرد». Plus: a restore brings back ALL local data
# even when keys fail, and the copy keeps its identity.
#   P  prepare : probe copies in slots 0/1 (login, account, device-bound session, install ids), a recorded
#                chip operation r1/s1 («ضبط کلید» stand-in); backup WITHOUT copy ids (like the old app's)
#   C  change  : after the backup slot 0 is used (runs, a new file, a new recorded operation r2)
#   U  dialog  : the draft finds both copies on the phone; «شروع بازیابی» shows the Persian dialog
#                (جایگزینی اطلاعات نسخه‌های موجود / ساخت نسخهٔ جدید / رد کردن / برای همه)        (gate)
#   M  replace : restore with the default choice (slot 0's copy running): NO new copy, live stays [0,1],
#                both copies' data equal the backup's (fingerprint of every carried file), the file made
#                after the backup is gone, r1 AND r2 answer (records merged), login/account/ANDROID_ID/
#                session/install ids as before                                                 (gate)
#   S  skip    : «رد کردن» for all -> nothing restored, nothing changed                       (gate)
#   N  new     : «ساخت نسخهٔ جدید» for slot 1 -> new copy in slot 2; the merge tool lists 1>2 as sure;
#                «فقط حذف نسخهٔ تکراری» -> slot 2 gone, slot 1 untouched                      (gate)
#   L  keys    : every software-key import fails (debug): the restore still finishes into the same copies
#                with ALL files (fingerprint equal), the copy starts and its data is still there   (gate)
#   B  bug     : Hamzad reinstalled, the backup restored twice with 0.2.45's behaviour (no copy ids, new
#                copies) -> duplicates in slots 2/3; «ادغام نسخه‌های تکراری» lists 0>2 and 1>3 as «احتمالی»
#                (screen checked); «نگه‌داشتن اطلاعات بازیابی‌شده» for 0>2: slot 2 gone, slot 0 has the
#                restored data, its own recorded operation o1 and the backup's r1 both answer, signed in;
#                «فقط حذف» for 1>3: slot 3 gone, slot 1 unchanged; no pairs left             (gate)
set -u
OUT=smoke-out; mkdir -p $OUT
. "$(dirname "$0")/adb-retry.sh"
export ADB_RETRY_LOG=$OUT/adb-retries.txt; : > $ADB_RETRY_LOG
adb_retry_install "${RUNNER_TEMP:-/tmp}/adb-retry-bin"
PKG=com.velora.mcsmoke
HOST=com.tiralta.hamzad
CLS=com.velora.multiclone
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
  res "  $(echo "$LINE" | cut -c1-1200)"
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
  res "  probe: $(echo "$PROBE" | grep -oE '(runs|login|acct|acctPw|aid|bound|fid|iid|uuid)=[^ ]*' | tr '\n' ' ')"
}
tok() { kv "$PROBE" login | sed -n 's/^prefs:\([0-9a-f]*\),.*/\1/p'; }
launch() { stop_all; dw launch --ei slot $1; probe_wait; }
# check_copy <slot> <token> <aid> <fid> : the copy starts signed in with the same identity and install id
check_copy() {
  launch $1
  CHK=1
  [ -n "$2" ] && [ "$(tok)" = "$2" ] || { res "  slot $1: login token '$(tok)' want '$2'"; CHK=0; }
  [ "$(kv "$PROBE" acct | cut -d: -f1)" = 1 ] && [ "$(kv "$PROBE" acctPw)" = ok ] || { res "  slot $1: account acct=$(kv "$PROBE" acct) acctPw=$(kv "$PROBE" acctPw)"; CHK=0; }
  [ "$(kv "$PROBE" aid)" = "$3" ] || { res "  slot $1: ANDROID_ID $(kv "$PROBE" aid) want $3"; CHK=0; }
  [ "$(kv "$PROBE" bound)" = ok ] || { res "  slot $1: device-bound session bound=$(kv "$PROBE" bound)"; CHK=0; }
  [ "$(kv "$PROBE" fid)" = "$4" ] || { res "  slot $1: install id fid=$(kv "$PROBE" fid) want $4"; CHK=0; }
}
fpof() { echo "$1" | tr -d '[]' | tr ',' '\n' | grep "^$2:" | head -1; }
hasfile() { timeout 30 adb shell "run-as $HOST ls blackbox/data/user/$1/$PKG/files/$2" 2>/dev/null | tr -d '\r' | grep -c "$2"; }
# ui_tap <text> : taps the first view whose text contains <text>
ui_dump() { timeout 40 adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; timeout 30 adb pull /sdcard/ui.xml $OUT/$1.xml >/dev/null 2>&1; timeout 30 adb exec-out screencap -p > $OUT/$1.png 2>/dev/null || true; }
ui_tap() {
  local xy
  xy=$(python3 - "$OUT/$1.xml" "$2" <<'PY'
import re, sys
x = open(sys.argv[1], encoding="utf-8").read()
for m in re.finditer(r'<node [^>]*>', x):
    n = m.group(0)
    t = re.search(r' text="([^"]*)"', n)
    b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n)
    if t and b and sys.argv[2] in t.group(1):
        a = list(map(int, b.groups())); print((a[0] + a[2]) // 2, (a[1] + a[3]) // 2); break
PY
)
  [ -n "$xy" ] && timeout 20 adb shell input tap $xy
  echo "$xy"
}
has_text() { grep -c "$2" $OUT/$1.xml 2>/dev/null; }
final() {
  timeout 90 adb logcat -d -v threadtime > $OUT/final-logcat.txt 2>/dev/null || true
  grep -E "HamzadSafeRestore|HamzadSafeBackup|HamzadBackup|AndroidRuntime|FATAL" $OUT/all-logcat.txt | tail -80 > $OUT/backup-log.txt || true
  echo "======== result"; cat $OUT/result.txt
  exit $RESULT
}
( timeout 3300 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- P
echo "======== P prepare + backup without copy ids (like the old app's)"
dw prepare; probe_wait
TOK0=$(tok); AID0=$(kv "$PROBE" aid); FID0=$(kv "$PROBE" fid)
launch 1
TOK1=$(tok); AID1=$(kv "$PROBE" aid); FID1=$(kv "$PROBE" fid)
stop_all
sb hwrec --ei slot 0 --es tag r1
sb hwrec --ei slot 1 --es tag s1
grant
sb setup --es password "$PW"
stop_all
sb backup --ez legacyids true
FPB=$(kv "$LINE" fp); IDS=$(kv "$LINE" ids); BF=$(kv "$LINE" file)
# the automatic backup (SafeBackupWorker) keeps writing newer backups (and prunes old ones): every restore
# below reads a kept copy of THIS backup
timeout 30 adb shell "cp $DIR/$BF $DIR/pinned-p.keep && ls -l $DIR/pinned-p.keep" 2>&1 | tr -d '\r' | sed 's/^/  P: /' | tee -a $OUT/result.txt
OK=1
[ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$TOK0" != "$TOK1" ] && [ -n "$FID0" ] && [ "$FID0" != "$FID1" ] || { res "  P: probe values missing"; OK=0; }
[ "$(kv "$LINE" copies)" = 2 ] && [ -n "$BF" ] || OK=0
echo "$IDS" | grep -q "$PKG@0:-:hwops=1" && echo "$IDS" | grep -q "$PKG@1:-:hwops=1" || { res "  P: backup ids/records: $IDS (want no ids, 1 record each)"; OK=0; }
res "  P: backup fingerprints $FPB"
verdict P-prepare-legacy-backup $OK
[ $OK = 1 ] || { RESULT=1; final; }

# ---- C
echo "======== C slot 0 used after the backup"
launch 0; launch 0
RUNS_C=$(kv "$PROBE" runs)
timeout 30 adb shell "run-as $HOST sh -c 'echo after > blackbox/data/user/0/$PKG/files/after-backup.txt'" >/dev/null 2>&1
stop_all
sb hwrec --ei slot 0 --es tag r2
sb fp; FPC=$(kv "$LINE" fp)
res "  C: slot 0 runs=$RUNS_C after-backup file=$(hasfile 0 after-backup.txt) fp $(fpof "$FPC" 0) (backup $(fpof "$FPB" 0))"

# ---- U
echo "======== U the dialog"
stop_all
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default --ez draftonly true
OK=1
echo "$(kv "$LINE" matched)" | grep -q "$PKG@0>0:slot_name" && echo "$(kv "$LINE" matched)" | grep -q "$PKG@1>1:slot_name" || { res "  U: matched=$(kv "$LINE" matched)"; OK=0; }
sb openrestore; sleep 4
ui_dump u-draft
res "  U: tap start at $(ui_tap u-draft 'شروع بازیابی')"
sleep 4
ui_dump u-dialog
for t in 'این نسخه‌ها الان روی گوشی هستند' 'جایگزینی اطلاعات نسخه‌های موجود' 'ساخت نسخهٔ جدید' 'رد کردن' 'برای همه'; do
  [ "$(has_text u-dialog "$t")" -ge 1 ] 2>/dev/null || { res "  U: dialog lacks «$t»"; OK=0; }
done
timeout 20 adb shell input keyevent KEYCODE_BACK; sleep 1
timeout 20 adb shell input keyevent KEYCODE_BACK; sleep 1
sb jobstate; [ "$(kv "$LINE" phase)" = DRAFT ] || { res "  U: dialog dismissed but the job is $(kv "$LINE" phase)"; OK=0; }
sb jobdismiss
verdict U-persian-dialog-before-overwrite $OK

# ---- M
echo "======== M restore into the existing copies (default choice), slot 0 running"
stop_all
dw launch --ei slot 0; sleep 6   # the copy is running: the restore must force-stop it before writing
LC0=$(wc -l < $OUT/all-logcat.txt 2>/dev/null || echo 0)
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  M: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) error=$(kv "$LINE" error)"; OK=0; }
[ "$(kv "$LINE" replaced)" = "[$PKG@0>0,$PKG@1>1]" ] || { res "  M: replaced=$(kv "$LINE" replaced)"; OK=0; }
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  M: NEW COPIES: live=$(kv "$LINE" live)"; OK=0; }
NA=$(tail -n +$LC0 $OUT/all-logcat.txt | grep -c "current data aside under")
[ "$NA" -ge 2 ] || { res "  M: current data not moved aside before writing ($NA)"; OK=0; }
sb fp; FPM=$(kv "$LINE" fp)
for s in 0 1; do [ "$(fpof "$FPM" $s)" = "$(fpof "$FPB" $s)" ] || { res "  M: slot $s data $(fpof "$FPM" $s) != backup $(fpof "$FPB" $s)"; OK=0; }; done
[ "$(hasfile 0 after-backup.txt)" = 0 ] || { res "  M: the file made after the backup is still there"; OK=0; }
sb hwstate --ei slot 0 --es tags r1,r2
[ "$(kv "$LINE" tags)" = "[r1:ok,r2:ok]" ] || { res "  M: recorded operations slot 0: $(kv "$LINE" tags) (want r1 from the backup AND r2 made after it)"; OK=0; }
sb hwstate --ei slot 1 --es tags s1
[ "$(kv "$LINE" tags)" = "[s1:ok]" ] || OK=0
sb origin --ei slot 0; [ "$(kv "$LINE" how)" = replace ] && [ "$(kv "$LINE" id)" != - ] || { res "  M: origin of slot 0 not recorded"; OK=0; }
check_copy 0 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
[ "$(kv "$PROBE" runs)" -lt "$RUNS_C" ] 2>/dev/null || { res "  M: runs $(kv "$PROBE" runs) (used copy had $RUNS_C: not the backup's data?)"; OK=0; }
check_copy 1 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
verdict M-restore-into-existing-copies-no-duplicates $OK

# ---- S
echo "======== S «رد کردن» for all"
stop_all
sb fp; FPS0=$(kv "$LINE" fp)
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch skip
OK=1
[ "$(kv "$LINE" restored)" = 0 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  S: restored=$(kv "$LINE" restored) live=$(kv "$LINE" live)"; OK=0; }
sb fp; [ "$(kv "$LINE" fp)" = "$FPS0" ] || { res "  S: data changed"; OK=0; }
sb jobdismiss
verdict S-skip-changes-nothing $OK

# ---- N
echo "======== N «ساخت نسخهٔ جدید» for slot 1, then the merge tool"
stop_all
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch new --es only "$PKG@1"
OK=1
NS=$(kv "$LINE" slots | sed -n "s/^$PKG@1>\([0-9]*\)$/\1/p")
[ -n "$NS" ] && [ "$NS" != 0 ] && [ "$NS" != 1 ] && [ "$(kv "$LINE" live)" = "[0,1,$NS]" ] || { res "  N: slots=$(kv "$LINE" slots) live=$(kv "$LINE" live)"; OK=0; NS=9; }
sb dups
[ "$(kv "$LINE" pairs)" = "[1>$NS:sure]" ] || { res "  N: pairs=$(kv "$LINE" pairs)"; OK=0; }
sb fp; FPN1=$(fpof "$(kv "$LINE" fp)" 1)
sb merge --ei orig 1 --ei dup $NS --es action delete
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  N: after «فقط حذف» live=$(kv "$LINE" live)"; OK=0; }
sb fp; [ "$(fpof "$(kv "$LINE" fp)" 1)" = "$FPN1" ] || { res "  N: slot 1 changed by deleting its duplicate"; OK=0; }
verdict N-new-copy-choice-and-delete-duplicate $OK

# ---- L
echo "======== L every key import fails: all local data still comes back"
launch 0; launch 0
stop_all
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch replace --ez failkeys true
OK=1
[ "$(kv "$LINE" restored)" = 2 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  L: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) live=$(kv "$LINE" live)"; OK=0; }
echo "$(kv "$LINE" keyIssues)" | grep -q "$PKG@0:keys" || { res "  L: the key failure was not noted: $(kv "$LINE" keyIssues)"; OK=0; }
sb fp; FPL=$(kv "$LINE" fp)
for s in 0 1; do [ "$(fpof "$FPL" $s)" = "$(fpof "$FPB" $s)" ] || { res "  L: slot $s data $(fpof "$FPL" $s) != backup $(fpof "$FPB" $s)"; OK=0; }; done
launch 0
[ "$(tok)" = "$TOK0" ] && [ "$(kv "$PROBE" fid)" = "$FID0" ] && [ "$(kv "$PROBE" aid)" = "$AID0" ] || { res "  L: data/identity not there after a start"; OK=0; }
res "  L (info): session under the failed key: bound=$(kv "$PROBE" bound) (an app may ask for one login; its files are all there)"
stop_all
sb fp; FPL2=$(kv "$LINE" fp)
[ "$(echo "$(fpof "$FPL2" 0)" | cut -d: -f2)" -ge "$(echo "$(fpof "$FPB" 0)" | cut -d: -f2)" ] 2>/dev/null || { res "  L: files disappeared after the start: $(fpof "$FPL2" 0)"; OK=0; }
verdict L-data-back-even-when-keys-fail $OK
# put the keys back (for B the install is new anyway)

# ---- B
echo "======== B the owner's phone: 0.2.45 restored the backup twice (duplicates), then the merge tool"
stop_all
res "  uninstall: $(timeout 120 adb uninstall $HOST 2>&1 | tr -d '\r' | tail -1)"
res "  install: $(timeout 180 adb install -r apks/host.apk 2>&1 | tr -d '\r' | tail -1)"
grant
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch new --ez like045 true
OK=1
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  B: first restore live=$(kv "$LINE" live)"; OK=0; }
launch 0; launch 0
stop_all
sleep 2
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch new --ez like045 true
[ "$(kv "$LINE" live)" = "[0,1,2,3]" ] || { res "  B: the bug was not reproduced: live=$(kv "$LINE" live)"; OK=0; }
for s in 0 1 2 3; do sb origin --ei slot $s; done   # info: no sources recorded (0.2.45); ids may exist from the automatic backup
sb dups
[ "$(kv "$LINE" pairs)" = "[0>2:guess,1>3:guess]" ] || { res "  B: pairs=$(kv "$LINE" pairs)"; OK=0; }
sb opendups; sleep 6
ui_dump b-dups
for t in 'ادغام نسخه‌های تکراری' 'احتمالی' 'نگه‌داشتن اطلاعات بازیابی‌شده' 'فقط حذف نسخهٔ تکراری'; do
  [ "$(has_text b-dups "$t")" -ge 1 ] 2>/dev/null || { res "  B: screen lacks «$t»"; OK=0; }
done
res "  B: tap keep at $(ui_tap b-dups 'نگه‌داشتن اطلاعات بازیابی‌شده')"; sleep 3
ui_dump b-confirm
[ "$(has_text b-confirm 'بله، منتقل و حذف کن')" -ge 1 ] 2>/dev/null || { res "  B: no Persian confirm before the merge"; OK=0; }
timeout 20 adb shell input keyevent KEYCODE_BACK; sleep 2
sb state; [ "$(kv "$LINE" live)" = "[0,1,2,3]" ] || { res "  B: something changed without a confirm: $(kv "$LINE" live)"; OK=0; }
stop_all
sb hwrec --ei slot 0 --es tag o1
sb fp; FPB1=$(fpof "$(kv "$LINE" fp)" 1); FPB2=$(fpof "$(kv "$LINE" fp)" 2)
sb merge --ei orig 0 --ei dup 2 --es action keep
[ "$(kv "$LINE" live)" = "[0,1,3]" ] || { res "  B: after keep live=$(kv "$LINE" live)"; OK=0; }
sb fp
[ "$(fpof "$(kv "$LINE" fp)" 0 | cut -d: -f2-)" = "$(echo "$FPB2" | cut -d: -f2-)" ] || { res "  B: slot 0 data $(fpof "$(kv "$LINE" fp)" 0) != duplicate's $FPB2"; OK=0; }
sb hwstate --ei slot 0 --es tags r1,o1
[ "$(kv "$LINE" tags)" = "[r1:ok,o1:ok]" ] || { res "  B: recorded operations after the merge: $(kv "$LINE" tags)"; OK=0; }
sb merge --ei orig 1 --ei dup 3 --es action delete
[ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  B: after delete live=$(kv "$LINE" live)"; OK=0; }
sb fp; [ "$(fpof "$(kv "$LINE" fp)" 1)" = "$FPB1" ] || { res "  B: slot 1 changed"; OK=0; }
sb dups; [ "$(kv "$LINE" pairs)" = "[]" ] || { res "  B: pairs left: $(kv "$LINE" pairs)"; OK=0; }
check_copy 0 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
check_copy 1 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
dw state --ei slot 2; res "  B (info) trash after the tool: $(kv "$LINE" trash)"
verdict B-duplicates-of-045-merged $OK

final
