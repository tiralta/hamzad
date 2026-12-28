package top.niunaijun.blackbox.utils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * 0.2.27: one general safety net for every system service call a copy makes.
 *
 * A copy runs inside the host's uid, so the system rejects a call that still names the copy's
 * own package ("Caller with uid N is not com.android.chrome", "... does not belong to ...") or
 * asks for another Android user ("asks to run as user -1 ... INTERACT_ACROSS_USERS_FULL").
 * Instead of a hook per method, such a SecurityException is retried once with every copy
 * package replaced by the host package and that user id replaced by the host's user. If the
 * retry fails too, the original exception is passed on unchanged.
 */
public final class HostRetry {
    private static final Pattern RUN_AS_USER = Pattern.compile("run as user (-?\\d+)");

    private HostRetry() {
    }

    /** Returns the retry's result, or throws {@code original} when no retry applies or it fails. */
    public static Object retryOrThrow(Object who, Method method, Object[] args, Throwable original) throws Throwable {
        if (!(original instanceof SecurityException) || args == null || args.length == 0) {
            throw original;
        }
        String msg = String.valueOf(original.getMessage());
        Object[] fixed = args.clone();
        boolean changed = false;

        Matcher m = RUN_AS_USER.matcher(msg);
        if (m.find()) {
            try {
                int bad = Integer.parseInt(m.group(1));
                int host = BlackBoxCore.getHostUserId();
                for (int i = fixed.length - 1; i >= 0; i--) {
                    if (fixed[i] instanceof Integer && (Integer) fixed[i] == bad && bad != host) {
                        fixed[i] = host;
                        changed = true;
                        break;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }

        String hostPkg = BlackBoxCore.getHostPkg();
        for (int i = 0; i < fixed.length; i++) {
            if (fixed[i] instanceof String) {
                String value = (String) fixed[i];
                if (!value.equals(hostPkg) && msg.contains(value) && isCopyPackage(value)) {
                    fixed[i] = hostPkg;
                    changed = true;
                }
            }
        }

        if (!changed) {
            throw original;
        }
        try {
            Object result = method.invoke(who, fixed);
            Slog.i("HostRetry", method.getName() + " retried as host after: " + msg);
            return result;
        } catch (InvocationTargetException e) {
            throw original;
        } catch (Throwable t) {
            throw original;
        }
    }

    private static boolean isCopyPackage(String value) {
        if (value.isEmpty() || value.indexOf('.') < 0) return false;
        try {
            return BlackBoxCore.get().isInstalled(value, BlackBoxCore.getUserId());
        } catch (Throwable t) {
            return false;
        }
    }
}
