#!/usr/bin/env bash
# 0.2.47 restore into the copies already on the phone (.github/workflows/delete-wipe.yml, job restorematch).
# Owner 1 Jan 2027 (real phone, 0.2.46): duplicates not recognised; a restore must put the backup INTO the
# copies of an app already on the phone, never make a new copy for an app that has one, make new copies
# only for apps with no copy (or for backup copies beyond the phone's), and clear the duplicates an
# earlier restore (0.2.45) made into «کلون‌های حذف‌شده» by itself. No question, no merge tool.
# Backups here have NO copy ids (like bridge 0.2.36d/e and 0.2.45 backups).
#   P  prepare : probe copies in slots 0/1 (slot 1 named «Work»), login, account, session, install ids, a
#                recorded chip operation; backup without copy ids                                  (gate)
#   C  change  : after the backup slot 0 is used (a new file) and a user-made empty copy is added (slot 2)
#   M2 user    : a user-made second copy with its own data («Work 2») is never touched        (gate)
#   M3 media   : Android/media + Android/obb of the filled copy moved aside (external root), none lost (gate)
#   M4 undo    : «برگرداندن» puts them back                                                   (gate)
#   M  ui      : restore from the screen: the info line «نسخه‌های موجود با اطلاعات پشتیبان جایگزین می‌شن»,
#                «شروع بازیابی» asks nothing; both copies filled, NO new copy, the user-made copy kept (not
#                restore-made), data = backup, signed in, same ANDROID_ID / install id              (gate)
#   R  renamed : phone slot 1 renamed «Personal» and used -> restore goes into it anyway          (gate)
#   L  keys    : every software-key import fails: still into the same copies with ALL files       (gate)
#   D  dups    : reinstall, 0.2.45 restores the backup twice -> [0,1,2,3] + a user-made copy with its own
#                data named «Work (2)» (slot 4); restore from the screen: 0/1 filled, 2/3 (same ANDROID_ID:
#                marked) in «کلون‌های حذف‌شده», slot 4 untouched, exactly one copy per backup copy, data = backup, the
#                Persian summary «۲ نسخهٔ تکراری حذف شد (تا ۳۰ روز قابل برگرداندن)»               (gate)
#   S  shifted : reinstall, 0.2.45 twice, the first set (0/1) deleted, slot 3 renamed «Work (2)» -> restore
#                goes into 2/3, zero new copies, data = backup, signed in                           (gate)
#   N  new     : only one copy left -> one filled + one new; no copy of the app -> all new          (gate)
#   F  fail    : 0.2.48: a «جایگزینی» whose commit fails for good (twice) puts the copy's own data back (gate)
#   T  trash   : 0.2.48: «حذف» takes Android/media + Android/obb into «کلون‌های حذف‌شده» (the engine's
#                uninstall deleted obb, media stayed in the slot) and «بازیابی» brings them back     (gate)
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
( timeout 5300 adb logcat -v threadtime > $OUT/all-logcat.txt 2>/dev/null & )

# ---- P
echo "======== P prepare + backup without copy ids"
dw prepare; probe_wait
TOK0=$(tok); AID0=$(kv "$PROBE" aid); FID0=$(kv "$PROBE" fid)
launch 1
TOK1=$(tok); AID1=$(kv "$PROBE" aid); FID1=$(kv "$PROBE" fid)
stop_all
sb rename --ei slot 1 --es name Work
sb hwrec --ei slot 0 --es tag r1
sb hwrec --ei slot 1 --es tag s1
grant
sb setup --es password "$PW"
stop_all
sb backup --ez legacyids true
FPB=$(kv "$LINE" fp); IDS=$(kv "$LINE" ids); BF=$(kv "$LINE" file)
timeout 30 adb shell "cp $DIR/$BF $DIR/pinned-p.keep && ls -l $DIR/pinned-p.keep" 2>&1 | tr -d '\r' | sed 's/^/  P: /' | tee -a $OUT/result.txt
OK=1
[ -n "$TOK0" ] && [ -n "$TOK1" ] && [ "$TOK0" != "$TOK1" ] && [ -n "$FID0" ] && [ "$FID0" != "$FID1" ] || { res "  P: probe values missing"; OK=0; }
[ "$(kv "$LINE" copies)" = 2 ] && [ -n "$BF" ] || OK=0
echo "$IDS" | grep -q "$PKG@0:-:hwops=1" && echo "$IDS" | grep -q "$PKG@1:-:hwops=1" || { res "  P: backup ids/records: $IDS (want no ids, 1 record each)"; OK=0; }
res "  P: backup fingerprints $FPB"
verdict P-prepare-legacy-backup $OK
[ $OK = 1 ] || { RESULT=1; final; }
# same data as the backup, whatever slot it is in now: fp_eq <phone slot> <backup slot> <fp line>
fp_eq() { [ "$(fpof "$3" $1 | cut -d: -f2-)" = "$(fpof "$FPB" $2 | cut -d: -f2-)" ]; }
# ui_restore <tag> : draft, the restore screen, «شروع بازیابی», wait for the end (job left for the caller)
ui_restore() {
  stop_all
  sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default --ez draftonly true
  DRAFT_MATCHED=$(kv "$LINE" matched)
  sb openrestore; sleep 5
  ui_dump $1-draft
  res "  $1: tap start at $(ui_tap $1-draft 'شروع بازیابی')"
  sleep 4
  ui_dump $1-after-tap
  for i in $(seq 1 100); do
    sb jobstate
    [ "$(kv "$LINE" phase)" = FINISHED ] && break
    sleep 5
  done
  JOB=$LINE
  sleep 3
  ui_dump $1-done
}
no_dialog() {
  local k=1
  for t in 'این نسخه‌ها الان روی گوشی هستند' 'ساخت نسخهٔ جدید' 'جایگزینی اطلاعات نسخه‌های موجود'; do
    [ "$(has_text $1 "$t")" -ge 1 ] 2>/dev/null && { res "  $1: a question was shown: «$t»"; k=0; }
  done
  return $((1 - k))
}

# ---- C
echo "======== C slot 0 used after the backup; a user-made copy"
launch 0; launch 0
RUNS_C=$(kv "$PROBE" runs)
timeout 30 adb shell "run-as $HOST sh -c 'echo after > blackbox/data/user/0/$PKG/files/after-backup.txt'" >/dev/null 2>&1
stop_all
sb hwrec --ei slot 0 --es tag r2
dw reclone
# the user-made second copy (slot 2) gets data of its own (like «Atomic Mail 2» with its own account)
launch 2
stop_all
timeout 30 adb shell "run-as $HOST sh -c 'echo mine > blackbox/data/user/2/$PKG/files/user-own.txt'" >/dev/null 2>&1
sb rename --ei slot 2 --es name "Work 2"
# slot 0's Android/media and Android/obb hold a file the backup does not have (the restore must move it aside)
sb mediawrite --ei slot 0 --es tag before
sb state; res "  C: live=$(kv "$LINE" live) slot 0 runs=$RUNS_C after-backup file=$(hasfile 0 after-backup.txt) user-made slot 2 own file=$(hasfile 2 user-own.txt)"

# ---- M
echo "======== M restore from the screen into the existing copies (no question)"
ui_restore m
OK=1
[ "$(has_text m-draft 'نسخه‌های موجود با اطلاعات پشتیبان جایگزین می‌شن')" -ge 1 ] 2>/dev/null || { res "  M: no info line on the restore screen"; OK=0; }
no_dialog m-after-tap || OK=0
echo "$DRAFT_MATCHED" | grep -q "$PKG@0>0:" && echo "$DRAFT_MATCHED" | grep -q "$PKG@1>1:" || { res "  M: matched=$DRAFT_MATCHED"; OK=0; }
[ "$(kv "$JOB" phase)" = FINISHED ] && [ "$(kv "$JOB" done)" = 2 ] || { res "  M: job $(echo "$JOB" | cut -c1-300)"; OK=0; }
[ "$(kv "$JOB" replaced)" = "[$PKG@0>0,$PKG@1>1]" ] || { res "  M: replaced=$(kv "$JOB" replaced)"; OK=0; }
[ "$(kv "$JOB" live)" = "[0,1,2]" ] || { res "  M: live=$(kv "$JOB" live) (want [0,1,2]: no new copy, the user-made slot 2 kept)"; OK=0; }
[ "$(kv "$JOB" dups)" = "[]" ] || { res "  M: removed a copy that is no duplicate: $(kv "$JOB" dups)"; OK=0; }
sb jobdismiss
[ "$(hasfile 2 user-own.txt)" = 1 ] || { res "  M: the user-made copy lost its own data"; OK=0; }
verdict M2-user-made-second-copy-never-touched $([ "$(hasfile 2 user-own.txt)" = 1 ] && [ "$(kv "$JOB" live)" = "[0,1,2]" ] && echo 1 || echo 0)
# Android/media + Android/obb moved aside on the external root (0.2.46 fix), never lost, and «برگرداندن» brings them back
OKM=1
tail -n +1 $OUT/all-logcat.txt | grep -E "rename failed|could not move the current data" | tail -3 | sed 's/^/  M3 log: /' | tee -a $OUT/result.txt
[ "$(grep -cE "rename failed|could not move the current data" $OUT/all-logcat.txt)" = 0 ] || OKM=0
sb mediastate --ei slot 0
res "  M3: after the restore: $(echo "$LINE" | cut -c1-300)"
[ "$(kv "$LINE" media)" = - ] && [ "$(kv "$LINE" obb)" = - ] || { res "  M3: the current media/obb file is still in the copy (not replaced)"; OKM=0; }
echo "$(kv "$LINE" aside)" | grep -q "media:before" && echo "$(kv "$LINE" aside)" | grep -q "obb:before" || { res "  M3: media/obb not in the kept-aside entry: $(kv "$LINE" aside)"; OKM=0; }
verdict M3-media-and-obb-moved-aside $OKM
sb fp; FPM=$(kv "$LINE" fp)
for s in 0 1; do fp_eq $s $s "$FPM" || { res "  M: slot $s data $(fpof "$FPM" $s) != backup $(fpof "$FPB" $s)"; OK=0; }; done
[ "$(hasfile 0 after-backup.txt)" = 0 ] || { res "  M: the file made after the backup is still there"; OK=0; }
sb hwstate --ei slot 0 --es tags r1,r2
[ "$(kv "$LINE" tags)" = "[r1:ok,r2:ok]" ] || { res "  M: recorded operations slot 0: $(kv "$LINE" tags)"; OK=0; }
check_copy 0 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
check_copy 1 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
stop_all
verdict M-ui-restore-into-existing-copies-no-question $OK
# «برگرداندن» of slot 0's kept-aside data: its media/obb files come back
sb mediastate --ei slot 0 --ez undo true
res "  M4: $(echo "$LINE" | cut -c1-300)"
verdict M4-undo-brings-media-and-obb-back $([ "$(kv "$LINE" media)" = before ] && [ "$(kv "$LINE" obb)" = before ] && echo 1 || echo 0)
stop_all
dw delete --ei slot 2; res "  M: user-made copy removed for the next cases: live $(kv "$LINE" live)"

# ---- R
echo "======== R renamed copy"
sb rename --ei slot 1 --es name Personal
launch 1; launch 1
stop_all
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default
OK=1
[ "$(kv "$LINE" restored)" = 2 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  R: restored=$(kv "$LINE" restored) live=$(kv "$LINE" live) matched=$(kv "$LINE" matched)"; OK=0; }
[ "$(kv "$LINE" replaced)" = "[$PKG@0>0,$PKG@1>1]" ] || { res "  R: replaced=$(kv "$LINE" replaced) matched=$(kv "$LINE" matched)"; OK=0; }
sb fp; FPR=$(kv "$LINE" fp)
for s in 0 1; do fp_eq $s $s "$FPR" || { res "  R: slot $s data differs from the backup"; OK=0; }; done
check_copy 1 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
verdict R-renamed-copy-filled $OK

# ---- L
echo "======== L every key import fails: all local data still comes back"
launch 0; launch 0
stop_all
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default --ez failkeys true
OK=1
[ "$(kv "$LINE" restored)" = 2 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  L: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) live=$(kv "$LINE" live)"; OK=0; }
echo "$(kv "$LINE" keyIssues)" | grep -q "$PKG@0:keys" || { res "  L: the key failure was not noted: $(kv "$LINE" keyIssues)"; OK=0; }
sb fp; FPL=$(kv "$LINE" fp)
for s in 0 1; do fp_eq $s $s "$FPL" || { res "  L: slot $s data $(fpof "$FPL" $s) != backup $(fpof "$FPB" $s)"; OK=0; }; done
launch 0
[ "$(tok)" = "$TOK0" ] && [ "$(kv "$PROBE" fid)" = "$FID0" ] && [ "$(kv "$PROBE" aid)" = "$AID0" ] || { res "  L: data/identity not there after a start"; OK=0; }
verdict L-data-back-even-when-keys-fail $OK

# ---- F
echo "======== F a replace that fails for good puts the copy's own data back"
launch 0; launch 1
stop_all
sb fp; FPF0=$(kv "$LINE" fp)
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default --ez failcommit true
OK=1
[ "$(kv "$LINE" restored)" = 0 ] && [ "$(kv "$LINE" failed)" = 2 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] || { res "  F: restored=$(kv "$LINE" restored) failed=$(kv "$LINE" failed) live=$(kv "$LINE" live) errors=$(kv "$LINE" errors)"; OK=0; }
sb fp; FPF1=$(kv "$LINE" fp)
for s in 0 1; do [ "$(fpof "$FPF1" $s)" = "$(fpof "$FPF0" $s)" ] || { res "  F: slot $s data $(fpof "$FPF1" $s) != its own before $(fpof "$FPF0" $s)"; OK=0; }; done
sb jobdismiss
verdict F-failed-replace-rolled-back $OK

# reinstall + 0.2.45's two restores (duplicates): [0,1,2,3]
make_045_dups() {
  stop_all
  res "  $1 uninstall: $(timeout 120 adb uninstall $HOST 2>&1 | tr -d '\r' | tail -1)"
  res "  $1 install: $(timeout 180 adb install -r apks/host.apk 2>&1 | tr -d '\r' | tail -1)"
  grant
  sb restore --es file pinned-p.keep --es password "$PW" --es onmatch new --ez like045 true
  launch 0
  stop_all; sleep 2
  sb restore --es file pinned-p.keep --es password "$PW" --es onmatch new --ez like045 true
  DUPS_LIVE=$(kv "$LINE" live)
  res "  $1: 0.2.45 state live=$DUPS_LIVE"
}

# ---- D
echo "======== D the owner's phone: 0.2.45 duplicates; the restore clears them by itself"
make_045_dups D
OK=1
[ "$DUPS_LIVE" = "[0,1,2,3]" ] || { res "  D: the 0.2.45 state was not reproduced"; OK=0; }
# plus a second copy the user made himself, with its own data and a similar name: never removed
dw reclone
launch 4
stop_all
timeout 30 adb shell "run-as $HOST sh -c 'echo mine > blackbox/data/user/4/$PKG/files/user-own.txt'" >/dev/null 2>&1
sb rename --ei slot 4 --es name "Work (2)"
sb fp; FPU=$(fpof "$(kv "$LINE" fp)" 4)
res "  D: user-made copy slot 4 own file=$(hasfile 4 user-own.txt) fp $FPU"
ui_restore d
no_dialog d-after-tap || OK=0
[ "$(kv "$JOB" phase)" = FINISHED ] && [ "$(kv "$JOB" done)" = 2 ] || { res "  D: job $(echo "$JOB" | cut -c1-300)"; OK=0; }
[ "$(kv "$JOB" replaced)" = "[$PKG@0>0,$PKG@1>1]" ] || { res "  D: replaced=$(kv "$JOB" replaced) matched=$DRAFT_MATCHED"; OK=0; }
[ "$(kv "$JOB" live)" = "[0,1,4]" ] || { res "  D: live=$(kv "$JOB" live) (want one copy per backup copy + the user-made slot 4)"; OK=0; }
echo "$(kv "$JOB" dups)" | grep -q "$PKG@4:" && { res "  D: THE USER-MADE COPY WAS REMOVED"; OK=0; }
echo "$(kv "$JOB" dups)" | grep -q "$PKG@2:" && echo "$(kv "$JOB" dups)" | grep -q "$PKG@3:" || { res "  D: dups=$(kv "$JOB" dups)"; OK=0; }
[ "$(has_text d-done '۲ نسخهٔ تکراری حذف شد (تا ۳۰ روز قابل برگرداندن)')" -ge 1 ] 2>/dev/null || { res "  D: no Persian summary line"; OK=0; }
res "  D (info) dups=$(kv "$JOB" dups)"
sb jobdismiss
dw trash
TS=$(kv "$LINE" entries | tr -d '[]' | tr ',' '\n' | cut -d: -f2 | sort -n | tr '\n' ' ' | sed 's/ $//')
[ "$TS" = "2 3" ] || { res "  D: trash slots '$TS' (want 2 3 in «کلون‌های حذف‌شده»): $(kv "$LINE" entries)"; OK=0; }
sb fp; FPD=$(kv "$LINE" fp)
for s in 0 1; do fp_eq $s $s "$FPD" || { res "  D: slot $s data differs from the backup"; OK=0; }; done
[ "$(fpof "$FPD" 4)" = "$FPU" ] && [ "$(hasfile 4 user-own.txt)" = 1 ] || { res "  D: user-made slot 4 changed: $(fpof "$FPD" 4) (was $FPU)"; OK=0; }
check_copy 0 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
check_copy 1 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
stop_all
dw restore --ei slot 2; res "  D: a removed duplicate comes back from the trash: $(echo "$LINE" | cut -c1-200)"
echo "$LINE" | grep -q "restored=[0-9]" || { res "  D: the duplicate could not be restored from the trash"; OK=0; }
verdict D-045-duplicates-cleared-into-trash $OK

# ---- S
echo "======== S shifted indexes: the first set deleted, slot 3 renamed"
make_045_dups S
OK=1
[ "$DUPS_LIVE" = "[0,1,2,3]" ] || { res "  S: the 0.2.45 state was not reproduced"; OK=0; }
stop_all
dw delete --ei slot 0; dw delete --ei slot 1
sb rename --ei slot 3 --es name "Work (2)"
sb state; [ "$(kv "$LINE" live)" = "[2,3]" ] || { res "  S: before live=$(kv "$LINE" live)"; OK=0; }
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default
[ "$(kv "$LINE" restored)" = 2 ] && [ "$(kv "$LINE" live)" = "[2,3]" ] || { res "  S: restored=$(kv "$LINE" restored) live=$(kv "$LINE" live) matched=$(kv "$LINE" matched)"; OK=0; }
[ "$(kv "$LINE" replaced)" = "[$PKG@0>2,$PKG@1>3]" ] || { res "  S: replaced=$(kv "$LINE" replaced) matched=$(kv "$LINE" matched)"; OK=0; }
res "  S (info) matched=$(kv "$LINE" matched)"
sb fp; FPS=$(kv "$LINE" fp)
fp_eq 2 0 "$FPS" && fp_eq 3 1 "$FPS" || { res "  S: data $(fpof "$FPS" 2) $(fpof "$FPS" 3) != backup $(fpof "$FPB" 0) $(fpof "$FPB" 1)"; OK=0; }
check_copy 2 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
check_copy 3 "$TOK1" "$AID1" "$FID1"; [ $CHK = 1 ] || OK=0
verdict S-shifted-indexes-zero-new-copies $OK

# ---- N
echo "======== N more backup copies than phone copies / no copy of the app"
stop_all
dw delete --ei slot 3
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default
OK=1
[ "$(kv "$LINE" restored)" = 2 ] || { res "  N1: restored=$(kv "$LINE" restored)"; OK=0; }
[ "$(kv "$LINE" replaced)" = "[$PKG@0>2]" ] && [ "$(kv "$LINE" live)" = "[1,2]" ] || { res "  N1: replaced=$(kv "$LINE" replaced) live=$(kv "$LINE" live) matched=$(kv "$LINE" matched)"; OK=0; }
sb fp; FPN=$(kv "$LINE" fp)
fp_eq 2 0 "$FPN" && fp_eq 1 1 "$FPN" || { res "  N1: data differs from the backup"; OK=0; }
stop_all
dw delete --ei slot 1; dw delete --ei slot 2
sb state; [ "$(kv "$LINE" live)" = "[]" ] || { res "  N2: before live=$(kv "$LINE" live)"; OK=0; }
sb restore --es file pinned-p.keep --es password "$PW" --es onmatch default
[ "$(kv "$LINE" restored)" = 2 ] && [ "$(kv "$LINE" live)" = "[0,1]" ] && [ "$(kv "$LINE" replaced)" = "[]" ] || { res "  N2: restored=$(kv "$LINE" restored) replaced=$(kv "$LINE" replaced) live=$(kv "$LINE" live)"; OK=0; }
sb fp; FPN2=$(kv "$LINE" fp)
for s in 0 1; do fp_eq $s $s "$FPN2" || { res "  N2: slot $s data differs from the backup"; OK=0; }; done
check_copy 0 "$TOK0" "$AID0" "$FID0"; [ $CHK = 1 ] || OK=0
verdict N-new-copies-only-where-needed $OK

# ---- T
echo "======== T delete keeps Android/media + obb in the trash, restore brings them back"
stop_all
sb mediawrite --ei slot 1 --es tag trashT
OK=1
[ "$(kv "$LINE" wrote)" = "[$PKG:true,$PKG:true]" ] || res "  T (info) wrote=$(kv "$LINE" wrote)"
dw delete --ei slot 1
sb mediastate --ei slot 1
[ "$(kv "$LINE" media)" = "-" ] && [ "$(kv "$LINE" obb)" = "-" ] || { res "  T: after «حذف» the slot still has media=$(kv "$LINE" media) obb=$(kv "$LINE" obb)"; OK=0; }
stop_all
dw restore --ei slot 1; res "  T: $(echo "$LINE" | cut -c1-200)"
sb mediastate --ei slot 1
[ "$(kv "$LINE" media)" = trashT ] && [ "$(kv "$LINE" obb)" = trashT ] || { res "  T: after «بازیابی» media=$(kv "$LINE" media) obb=$(kv "$LINE" obb) (want trashT)"; OK=0; }
verdict T-trash-keeps-media-and-obb $OK

final
