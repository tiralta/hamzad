package top.niunaijun.blackbox.utils;

/**
 * 0.2.22: DeviceConfig reads inside a copy on Android 13/14 (API 33/34).
 *
 * On those versions Settings.Config.getStrings (DeviceConfig.getProperties/getBoolean) first
 * checks READ_DEVICE_CONFIG in the CALLING app (checkCallingOrSelfPermission), and the Settings
 * provider checks it again for LIST_config. The phone's Google Services Framework holds it; a
 * copy runs as the host app, which does not, so GSF's GservicesProvider.onCreate
 * (GservicesStorageState.isGmsCoreStorageEnabled -> DeviceConfig.getBoolean) threw
 * "Permission denial: reading from settings requires:android.permission.READ_DEVICE_CONFIG".
 * The copy's Gservices provider never installed, every Gservices read of every Google copy
 * failed and was retried (each retry: engine resolve + a new GservicesProvider in GSF's copy
 * process). Play Store 35.6 (GMS smoke API 34 image) does ~460 such reads per process start,
 * ~30 ms each, partly on the main thread inside Application.onCreate: bindApplication took
 * 15-19 s instead of 0.3-2 s and the ProxyService bind ANRed (runs 51930697642 attempt 1,
 * 51987936849). Android 15+ no longer enforces this read.
 *
 * Inside a copy (API 33/34 only) the client-side check is answered "granted", and a LIST_config /
 * GET_config the Settings provider still refuses reads as "no flags" (null result, which
 * Settings.NameValueCache treats as an empty map), so DeviceConfig returns each caller's
 * default value. Writes are untouched (SettingsWrites). Pure, JVM-tested.
 */
public final class DeviceConfigAccess {
    private DeviceConfigAccess() {}

    public static final String READ_DEVICE_CONFIG = "android.permission.READ_DEVICE_CONFIG";
    private static final int API_33 = 33;
    private static final int API_34 = 34;

    /** True when a copy's own READ_DEVICE_CONFIG check should be answered granted. */
    public static boolean grantInCopy(String permission, int sdkInt, boolean inCopy) {
        return inCopy && sdkInt >= API_33 && sdkInt <= API_34 && READ_DEVICE_CONFIG.equals(permission);
    }

    /** The Settings provider call() method names that read DeviceConfig flags. */
    public static boolean isConfigReadMethod(String method) {
        return "LIST_config".equals(method) || "GET_config".equals(method);
    }

    /** True when the String arguments of a Settings provider call() name a DeviceConfig read. */
    public static boolean isConfigReadCall(Object[] args) {
        if (args == null) return false;
        for (Object a : args) {
            if (a instanceof String && isConfigReadMethod((String) a)) return true;
        }
        return false;
    }

    /** True when a refused config read inside a copy is answered "no flags" instead of thrown. */
    public static boolean answerRefusedReadAsEmpty(Object[] args, Throwable cause, int sdkInt) {
        return sdkInt >= API_33 && sdkInt <= API_34 && isConfigReadCall(args)
                && cause instanceof SecurityException;
    }
}
