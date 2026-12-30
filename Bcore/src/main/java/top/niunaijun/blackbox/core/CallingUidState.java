package top.niunaijun.blackbox.core;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.utils.HostIdentity;
import top.niunaijun.blackbox.utils.Slog;

/**
 * 0.2.40: Java side of the Binder.getCallingUid hook (BinderHook.cpp).
 *
 * The hook replaces a @CriticalNative method and must never call into Java (phone reports
 * #65-#67: copies died in ART's GC stack walk, art::ArtMethod::GetOatMethodQuickCode, under the
 * 0.2.39 hook's JNI callback). So everything the old NativeCore.getCallingUid read from Java is
 * handed to native memory ahead of time: this copy's own appId and callingBUid (from its
 * AppConfig), and pid -> appId answers of the engine for other copy processes that call it. A pid
 * the hook has not seen is queued; the "hz-calling-uid" thread here asks the engine
 * (BActivityManagerService.getAppIdForPid, cached as in 0.2.6) and stores the answer, and also
 * remembers that process's package so its next processes are known without asking.
 */
public final class CallingUidState {
    private static final String TAG = "CallingUidState";
    private static final String WEBVIEW = "com.google.android.webview";
    private static final int HIT_TTL_MS = 60_000;
    private static final int MISS_TTL_MS = 2_000;

    private static volatile boolean sStarted;
    private static final Set<Integer> sMissLogged = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private CallingUidState() {
    }

    /** This process's copy identity ([config] null = not a copy, or its engine link died). */
    public static void onConfig(AppConfig config) {
        try {
            int host = BlackBoxCore.getHostUid();
            if (config == null) {
                NativeCore.setUidState(0, host, -1, -1, 0);
                return;
            }
            int own = top.niunaijun.blackbox.core.system.user.BUserHandle.getAppId(config.buid);
            NativeCore.setUidState(1, host, own, config.callingBUid, WEBVIEW.equals(config.packageName) ? 1 : 0);
            if (config.packageName != null && HostIdentity.isAppUid(own)) {
                NativeCore.putPackageAppId(config.packageName, own);
            }
            attachTable(own);
            startResolver(config);
        } catch (Throwable t) {
            Slog.w(TAG, "calling uid state not set: " + t);
        }
    }

    private static volatile boolean sTableTried;

    /** The pid -> appId table every copy process shares (engine proc dir), with this process in it. */
    private static synchronized void attachTable(int ownAppId) {
        if (sTableTried) return;
        sTableTried = true;
        try {
            java.io.File dir = top.niunaijun.blackbox.core.env.BEnvironment.getProcDir();
            if (!dir.isDirectory()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "calling-pids.tbl");
            android.os.ParcelFileDescriptor pfd = android.os.ParcelFileDescriptor.open(f,
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE | android.os.ParcelFileDescriptor.MODE_CREATE);
            try {
                boolean ok = NativeCore.attachPidTable(pfd.getFd(), ownAppId);
                if (!ok) Slog.w(TAG, "pid table not mapped");
            } finally {
                pfd.close();
            }
        } catch (Throwable t) {
            Slog.w(TAG, "pid table unavailable: " + t);
        }
    }

    private static synchronized void startResolver(AppConfig config) {
        if (sStarted) return;
        sStarted = true;
        final String proc = config.processName;
        final int fallback = config.callingBUid;
        Thread t = new Thread(() -> {
            while (true) {
                int[] pids;
                try {
                    pids = NativeCore.awaitUidMisses(30_000);
                } catch (Throwable e) {
                    Slog.w(TAG, "resolver stopped: " + e);
                    return;
                }
                if (pids == null) continue;
                for (int pid : pids) {
                    int a = -1;
                    try {
                        a = HostIdentity.ENGINE_PIDS.appIdOf(pid);
                    } catch (Throwable ignored) {
                    }
                    boolean app = HostIdentity.isAppUid(a);
                    try {
                        NativeCore.putPidAppId(pid, a, app ? HIT_TTL_MS : MISS_TTL_MS);
                        if (app) {
                            String pkg = NativeCore.cmdlinePackage(pid);
                            if (usablePackageKey(pkg)) NativeCore.putPackageAppId(pkg, a);
                        }
                    } catch (Throwable e) {
                        Slog.w(TAG, "store failed: " + e);
                    }
                    if (!app && sMissLogged.size() < 64 && sMissLogged.add(pid)) {
                        Slog.w(TAG, "MultiCloneCaller MISS pid=" + pid + " in " + proc + " -> callingBUid " + fallback);
                    }
                }
            }
        }, "hz-calling-uid");
        t.setDaemon(true);
        t.start();
    }

    /** A process name usable as a package key: dotted, not the host's own process names. */
    static boolean usablePackageKey(String pkg) {
        if (pkg == null || pkg.indexOf('.') <= 0) return false;
        String host = null;
        try {
            host = BlackBoxCore.getHostPkg();
        } catch (Throwable ignored) {
        }
        return host == null || !pkg.equals(host);
    }
}
