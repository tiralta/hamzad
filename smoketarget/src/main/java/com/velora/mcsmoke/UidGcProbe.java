package com.velora.mcsmoke;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 0.2.40 uidgc smoke: phone reports #65/#66/#67 (Play Store copy, 0.2.36, Android 17) died in
 * ART's garbage collector while it walked the stack of a thread that was inside
 * Binder.getCallingUid(): art::ArtMethod::GetOatMethodQuickCode SIGSEGV / "Check failed:
 * found_virtual", with libblackbox.so -> JNI CallStaticIntMethod -> NativeCore.getCallingUid
 * on that stack. Binder.getCallingUid is a @CriticalNative method: no JNIEnv, no managed-to-native
 * transition, so calling back into Java from its replacement corrupts the stack the GC walks.
 *
 * This probe does what a busy app does, all at once, for [seconds]: several threads call
 * Binder.getCallingUid() in a loop (the way Play Store / GMS / Chrome do on every binder call),
 * two threads make real binder calls into the system (PackageManager), and one thread forces
 * garbage collections with allocations in between. Old engine: the copy dies within seconds.
 * Logs UIDGC_START / UIDGC_DONE <id> calls=.. gcs=.. binder=.. uid=..
 */
final class UidGcProbe {
    private static final String TAG = "MCSMOKE";

    private UidGcProbe() {
    }

    /** Recursion (not inlined) that ends in calls into the runtime. */
    static Object deep(int n, int i) {
        if (n > 0) {
            Object o = deep(n - 1, i + 1);
            return (i & 1) == 0 ? o : new Object[]{o};
        }
        String s = ("uidgc-" + (i & 1023)).intern();
        // 0.2.43: one large array per 256 calls (was 16). With 4 callers at 16 the probe made ~180 MB of
        // large-object garbage every few ms: live heap stayed ~9 MB, but on API 31-33 ART a caller lost the
        // race against the other callers right after its blocking GC and the probe copy died of a Java
        // OutOfMemoryError in its own junk (E33 0.2.43 2/2, E31/E32 0.2.40), not of the hook.
        Object big = (i & 255) == 0 ? new long[40_000] : null;
        Runtime.getRuntime().freeMemory();
        return big != null ? big : s;
    }

    static void start(Context context, String id, int seconds) {
        final Context app = context.getApplicationContext();
        new Thread(() -> run(app, id, seconds), "uidgc-main").start();
    }

    private static void run(Context context, String id, int seconds) {
        final AtomicBoolean stop = new AtomicBoolean(false);
        final AtomicLong calls = new AtomicLong();
        final AtomicLong gcs = new AtomicLong();
        final AtomicLong binder = new AtomicLong();
        final AtomicLong oom = new AtomicLong();
        final int[] lastUid = {-1};
        Log.i(TAG, "UIDGC_START " + id + " seconds=" + seconds + " pid=" + android.os.Process.myPid());
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int depth = 3 + t;
            threads.add(new Thread(() -> {
                Object[] keep = new Object[64];
                int i = 0;
                while (!stop.get()) {
                    // A deeper call that enters the runtime (native String.intern, a large array)
                    // and returns first, so the thread's last recorded managed frame is one that
                    // is gone when getCallingUid runs: the shape of the Play Store binder thread
                    // in #67 (app code -> runtime -> back -> getCallingUid).
                    try {
                        keep[i++ & 63] = deep(depth, i);
                    } catch (OutOfMemoryError e) {
                        // The probe's own garbage outran the collector: drop it and go on (counted).
                        java.util.Arrays.fill(keep, null);
                        oom.incrementAndGet();
                    }
                    int u = Binder.getCallingUid();
                    lastUid[0] = u;
                    calls.incrementAndGet();
                }
            }, "uidgc-caller-" + t));
        }
        final PackageManager pm = context.getPackageManager();
        final String self = context.getPackageName();
        for (int t = 0; t < 2; t++) {
            threads.add(new Thread(() -> {
                while (!stop.get()) {
                    try {
                        pm.getPackageInfo(self, 0);
                        pm.getApplicationInfo(self, 0);
                        binder.incrementAndGet();
                    } catch (Throwable ignored) {
                    }
                    Binder.getCallingUid();
                }
            }, "uidgc-binder-" + t));
        }
        threads.add(new Thread(() -> {
            while (!stop.get()) {
                try {
                    byte[][] junk = new byte[256][];
                    for (int k = 0; k < junk.length; k++) junk[k] = new byte[1024 + (k & 255)];
                } catch (OutOfMemoryError e) {
                    oom.incrementAndGet();
                }
                Runtime.getRuntime().gc();
                gcs.incrementAndGet();
                SystemClock.sleep(5);
            }
        }, "uidgc-gc"));
        long t0 = SystemClock.uptimeMillis();
        for (Thread t : threads) t.start();
        SystemClock.sleep(seconds * 1000L);
        stop.set(true);
        for (Thread t : threads) {
            try {
                t.join(5000);
            } catch (InterruptedException ignored) {
            }
        }
        Log.i(TAG, "UIDGC_DONE " + id + " calls=" + calls.get() + " gcs=" + gcs.get() + " binder=" + binder.get()
                + " uid=" + lastUid[0] + " oom=" + oom.get() + " ms=" + (SystemClock.uptimeMillis() - t0));
    }
}
