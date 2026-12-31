# 0.2.43 shared helpers (sourced by offdevice.sh and the bridge migration script): a stand-in for a
# slot's Google sign-in, since CI has no Google account.
#   - a "com.google" account in the slot (made by the probe copy, GoogleStandInProbe: marker gacct-add);
#     in the slot it belongs to Google Play services, so it travels with the slot's Google services
#   - Play-services-like files in the slot's com.google.android.gms data (shared_prefs, databases, files)
#   - a file in app_chimera (Play services' downloaded modules: deliberately NOT backed up)
# Needs: PKG (probe package), res().
GMSP=com.google.android.gms
# gs_mark <host> <slot>: the probe copy adds the stand-in account on its next start
gs_mark() {
  timeout 30 adb shell "run-as $1 sh -c 'mkdir -p blackbox/data/user/$2/$PKG/files && echo 1 > blackbox/data/user/$2/$PKG/files/gacct-add && echo marked'" 2>&1 | tr -d '\r'
}
# gs_write <host> <slot> <token>: Play-services-like data in the slot (GMS must be installed there)
gs_write() {
  timeout 60 adb shell "run-as $1 sh -c 'cd blackbox/data/user/$2/$GMSP && mkdir -p shared_prefs databases files app_chimera && echo $3 > shared_prefs/hz_standin.xml && echo $3 > databases/hz_standin.db && echo $3 > files/hz_standin.txt && echo $3 > app_chimera/hz_skip.bin && echo written'" 2>&1 | tr -d '\r'
}
# gs_read <host> <slot>: "<prefs>,<db>,<files>,<chimera>" (- when missing)
gs_read() {
  timeout 60 adb shell "run-as $1 sh -c 'cd blackbox/data/user/$2/$GMSP 2>/dev/null || { echo nodir; exit 0; }; for f in shared_prefs/hz_standin.xml databases/hz_standin.db files/hz_standin.txt app_chimera/hz_skip.bin; do if [ -f \$f ]; then cat \$f; else echo -; fi; done'" 2>&1 | tr -d '\r' | paste -sd, -
}
# gs_aid <host> <slot>: the ANDROID_ID file restored for the slot's Play services (- when none)
gs_aid() {
  timeout 30 adb shell "run-as $1 sh -c 'cat blackbox/keystore/$2/$GMSP/android_id 2>/dev/null || echo -'" 2>&1 | tr -d '\r' | head -1
}
# gs_has <host> <slot>: 1 when Play services' data folder exists in the slot
gs_has() {
  timeout 30 adb shell "run-as $1 sh -c 'test -d blackbox/data/user/$2/$GMSP && echo 1 || echo 0'" 2>&1 | tr -d '\r' | head -1
}
