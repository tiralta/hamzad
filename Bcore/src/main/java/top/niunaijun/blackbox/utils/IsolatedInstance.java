package top.niunaijun.blackbox.utils;

/**
 * 0.2.35: one process per isolated-service instance, like Android.
 *
 * Android 10+ bindIsolatedService(intent, flags, instanceName, ...) creates a separate isolated
 * process for every distinct instanceName of the same manifest service (Android names it
 * {@code <processName>:<serviceClass>:<instanceName>}). Chrome / Chromium renderers rely on it:
 * every renderer is SandboxedProcessService0 bound with its own instance name, and
 * ChildProcessService serves exactly one browser connection per process ("Illegal child process
 * reuse"; onBind returns the same binder to a second client, which then overwrites the first
 * client's command line / file descriptors).
 *
 * The engine dropped the instance name, so every renderer of a copy's Chrome (the spare
 * renderer, the next tab's renderer) was sent into the one process
 * {@code com.android.chrome:sandboxed_process0}. Two browser connections then shared one
 * renderer (chrome-probe run 52617203715, API 35: two onServiceDisconnected for the same pid),
 * the renderer ran with the other connection's IPC channel and exited cleanly ~35 ms after
 * loading the library ("ChildProcessService: Exiting child process") -> "Aw, Snap!" on every
 * later page; on API 37 the same quick exits put the process into the crash-loop backoff and
 * the next binds were refused (MultiCloneBind REFUSED SandboxedProcessService0/1).
 */
public final class IsolatedInstance {
    /** Intent extra carrying the instance name from the copy to the engine. */
    public static final String EXTRA = "_B_|_instance_";
    /** Prefix of the Intent identifier that keeps instances apart in the engine's records. */
    public static final String ID_PREFIX = "hz-instance:";

    private IsolatedInstance() {
    }

    /** The instance name made safe for a process name, or null for none. */
    public static String sanitize(String instanceName) {
        if (instanceName == null || instanceName.isEmpty()) return null;
        StringBuilder b = new StringBuilder(instanceName.length());
        boolean changed = false;
        for (int i = 0; i < instanceName.length(); i++) {
            char c = instanceName.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-') {
                b.append(c);
            } else {
                b.append('_');
                changed = true;
            }
        }
        if (b.length() > 48) {
            return "h" + Integer.toHexString(instanceName.hashCode());
        }
        if (changed) {
            b.append('-').append(Integer.toHexString(instanceName.hashCode()));
        }
        return b.toString();
    }

    /**
     * Process of one instance: {@code <processName>:<serviceClass>:<instance>} (Android's form),
     * or the service's own process when there is no instance name.
     */
    public static String processName(String packageName, String processName, String serviceClass,
                                     String instanceName) {
        String base = processName == null || processName.isEmpty() ? packageName : processName;
        String inst = sanitize(instanceName);
        if (inst == null || base == null) return base;
        String cls = serviceClass == null ? "" : serviceClass;
        if (cls.startsWith(".") && packageName != null) cls = packageName + cls;
        return cls.isEmpty() ? base + ":" + inst : base + ":" + cls + ":" + inst;
    }

    /** Intent identifier for one instance. */
    public static String identifier(String instanceName) {
        String inst = sanitize(instanceName);
        return inst == null ? null : ID_PREFIX + inst;
    }
}
