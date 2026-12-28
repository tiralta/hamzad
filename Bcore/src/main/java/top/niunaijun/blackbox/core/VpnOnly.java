package top.niunaijun.blackbox.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import android.os.Handler;
import android.os.HandlerThread;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.Slog;

/**
 * 0.2.28 «فقط با VPN» (per copy, off by default): the copy has no internet while no VPN is
 * connected on the phone, and gets it back by itself as soon as one connects.
 *
 * The switch is a flag file {@code blackbox/netrule/<slot>/<package>.vpnonly} (Hamzad's own
 * folder; written by the host, read by the copy's processes at start). In the copy's process
 * the native guard (NetGuard.cpp) refuses every internet connect/send (loopback stays allowed)
 * while {@link #sVpnUp} is false; a network callback flips it the moment a VPN comes or goes.
 */
public final class VpnOnly {
    private static final String TAG = "VpnOnly";
    private static volatile boolean sVpnUp;

    private VpnOnly() {}

    private static File flag(int slot, String pkg) {
        return new File(new File(new File(BEnvironment.getVirtualRoot(), "netrule"), String.valueOf(slot)), pkg + ".vpnonly");
    }

    public static boolean isOn(int slot, String pkg) {
        try {
            return flag(slot, pkg).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- 0.2.31 scope «همهٔ کلون‌های این برنامه» ----
    // A package-level rule lives in netrule/all/<pkg>.vpnonly. A copy follows it unless it has its
    // own rule (slot flag) or was excluded from it (netrule/<slot>/<pkg>.vpnoff). Copies made later
    // follow it too, because the rule is read when a copy starts, not copied into the slot.
    public static final int SRC_NONE = 0, SRC_OWN = 1, SRC_PKG = 2;

    private static File pkgFlag(String pkg) {
        return new File(new File(new File(BEnvironment.getVirtualRoot(), "netrule"), "all"), pkg + ".vpnonly");
    }

    private static File optOutFlag(int slot, String pkg) {
        return new File(new File(new File(BEnvironment.getVirtualRoot(), "netrule"), String.valueOf(slot)), pkg + ".vpnoff");
    }

    public static boolean isPkgOn(String pkg) {
        try {
            return pkgFlag(pkg).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isOptedOut(int slot, String pkg) {
        try {
            return optOutFlag(slot, pkg).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Where this copy's rule comes from: its own, the whole app's, or none. */
    public static int source(int slot, String pkg) {
        if (isOn(slot, pkg)) return SRC_OWN;
        if (!isOptedOut(slot, pkg) && isPkgOn(pkg)) return SRC_PKG;
        return SRC_NONE;
    }

    public static boolean effectiveOn(int slot, String pkg) {
        return source(slot, pkg) != SRC_NONE;
    }

    /** The rule text that applies to this copy ("" = any VPN, also when no rule applies). */
    public static String effectiveText(int slot, String pkg) {
        int src = source(slot, pkg);
        if (src == SRC_OWN) return allowedText(slot, pkg);
        if (src == SRC_PKG) return pkgText(pkg);
        return "";
    }

    public static String pkgText(String pkg) {
        return readText(pkgFlag(pkg));
    }

    public static void setPkgOn(String pkg, boolean on, String ips) throws IOException {
        File f = pkgFlag(pkg);
        if (on) {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdirs " + p);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write((ips == null ? "" : ips.trim()).getBytes(StandardCharsets.UTF_8));
            }
        } else if (f.exists() && !f.delete()) {
            throw new IOException("delete " + f);
        }
    }

    /** Exclude (or take back) one copy from the app-wide rule; excluding also drops its own rule. */
    public static void setOptOut(int slot, String pkg, boolean out) throws IOException {
        File f = optOutFlag(slot, pkg);
        if (out) {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdirs " + p);
            if (!f.exists() && !f.createNewFile()) throw new IOException("create " + f);
        } else if (f.exists() && !f.delete()) {
            throw new IOException("delete " + f);
        }
    }

    public static void setOn(int slot, String pkg, boolean on) throws IOException {
        setOn(slot, pkg, on, null);
    }

    /**
     * 0.2.29: {@code ips} = the exit IPs the user allows (comma or space separated; a trailing
     * "*" or a shorter prefix like "185.12." matches a range). Empty = any VPN.
     */
    public static void setOn(int slot, String pkg, boolean on, String ips) throws IOException {
        File f = flag(slot, pkg);
        if (on) {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdirs " + p);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write((ips == null ? "" : ips.trim()).getBytes(StandardCharsets.UTF_8));
            }
            setOptOut(slot, pkg, false);
        } else if (f.exists() && !f.delete()) {
            throw new IOException("delete " + f);
        }
    }

    /** The allowed exit IPs as the user typed them ("" = any VPN). */
    public static String allowedText(int slot, String pkg) {
        return readText(flag(slot, pkg));
    }

    private static String readText(File f) {
        if (!f.isFile()) return "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) b.append(line).append(' ');
            return b.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }

    static List<String> parse(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String part : text.split("[,\\s]+")) {
            String p = part.trim();
            if (p.endsWith("*")) p = p.substring(0, p.length() - 1);
            if (!p.isEmpty()) out.add(p.toLowerCase());
        }
        return out;
    }

    static boolean matches(String ip, List<String> allowed) {
        if (ip == null) return false;
        String v = ip.trim().toLowerCase();
        for (String a : allowed) {
            if (v.equals(a)) return true;
            if ((a.endsWith(".") || a.endsWith(":")) && v.startsWith(a)) return true;
        }
        return false;
    }

    /**
     * 0.2.29: a rule is IPs/prefixes ("185.12.*"), countries ("DE NL") and/or excluded countries
     * ("!IR"). Countries suit VPNs whose exit IP changes on every connection. Unknown country = no.
     */
    static boolean allowedNow(Network vpn, List<String> rules) {
        List<String> ips = new ArrayList<>(), in = new ArrayList<>(), out = new ArrayList<>(), apps = new ArrayList<>();
        for (String r : rules) {
            if (r.startsWith("app:")) apps.add(r.substring(4));
            else if (r.matches("![a-z]{2}")) out.add(r.substring(1));
            else if (r.matches("[a-z]{2}")) in.add(r);
            else ips.add(r);
        }
        if (!apps.isEmpty()) {
            // 0.2.29: the chosen VPN app must be the one running (Usage access; Android hides
            // the VPN's owner from other apps, so its foreground service is the evidence)
            java.util.Set<String> active = activeVpnApps(BlackBoxCore.getContext());
            // parse() lower-cases the rule, so compare the running app's package lower-cased too
            // (0.2.30: a VPN app with capitals in its package never matched)
            boolean ok = active != null && active.size() == 1 && apps.contains(active.iterator().next().toLowerCase());
            Slog.i(TAG, "vpn apps active=" + active + " allowed=" + ok);
            if (ok) return true;
            if (ips.isEmpty() && in.isEmpty() && out.isEmpty()) return false;
        }
        String ip = null;
        if (!ips.isEmpty()) {
            ip = exitIp(vpn);
            if (matches(ip, ips)) {
                Slog.i(TAG, "exit ip " + ip + " allowed by ip");
                return true;
            }
        }
        if (in.isEmpty() && out.isEmpty()) {
            Slog.i(TAG, "exit ip " + ip + " not allowed");
            return false;
        }
        String cc = exitCountry(vpn);
        boolean ok = cc != null && (in.isEmpty() || in.contains(cc)) && !out.contains(cc);
        Slog.i(TAG, "exit country " + cc + " allowed=" + ok);
        return ok;
    }

    /** Installed VPN apps (declare an android.net.VpnService service): {package, label}. */
    public static List<String[]> vpnApps(Context ctx) {
        List<String[]> out = new ArrayList<>();
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (android.content.pm.ResolveInfo ri : pm.queryIntentServices(new android.content.Intent("android.net.VpnService"), 0)) {
                String pkg = ri.serviceInfo.packageName;
                if (pkg.equals(ctx.getPackageName()) || !seen.add(pkg)) continue;
                out.add(new String[]{pkg, String.valueOf(ri.serviceInfo.applicationInfo.loadLabel(pm))});
            }
        } catch (Throwable t) {
            Slog.w(TAG, "vpn apps: " + t);
        }
        return out;
    }

    /**
     * 0.2.30: «اپ VPN مشخص» reads foreground-service start/stop usage events, which Android
     * records from 10 (API 29) on; below that the option is not offered.
     */
    public static boolean appModeSupported() {
        return android.os.Build.VERSION.SDK_INT >= 29;
    }

    /** True when Hamzad has Usage access (Settings, Usage access). */
    @SuppressWarnings("deprecation")
    public static boolean usageAccess(Context ctx) {
        try {
            android.app.AppOpsManager ops = (android.app.AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            // unsafeCheckOpNoThrow is API 29+; minSdk is 26 (0.2.30: it threw there and read as "no access")
            int mode = android.os.Build.VERSION.SDK_INT >= 29
                    ? ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), ctx.getPackageName())
                    : ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), ctx.getPackageName());
            return mode == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** VPN apps whose foreground service is running now (last 3 days of usage events), or null without Usage access. */
    public static java.util.Set<String> activeVpnApps(Context ctx) {
        if (!appModeSupported() || !usageAccess(ctx)) return null;
        java.util.Set<String> vpn = new java.util.HashSet<>();
        for (String[] a : vpnApps(ctx)) vpn.add(a[0]);
        java.util.Map<String, Boolean> state = new java.util.HashMap<>();
        try {
            android.app.usage.UsageStatsManager usm = (android.app.usage.UsageStatsManager) ctx.getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents ev = usm.queryEvents(now - 3L * 24 * 3600 * 1000, now);
            android.app.usage.UsageEvents.Event e = new android.app.usage.UsageEvents.Event();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                String pkg = e.getPackageName();
                if (!vpn.contains(pkg)) continue;
                int t = e.getEventType();
                if (t == 19) state.put(pkg, true);            // FOREGROUND_SERVICE_START
                else if (t == 20) state.put(pkg, false);      // FOREGROUND_SERVICE_STOP
            }
        } catch (Throwable t) {
            Slog.w(TAG, "usage events: " + t);
            return null;
        }
        java.util.Set<String> active = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, Boolean> en : state.entrySet()) if (en.getValue()) active.add(en.getKey());
        return active;
    }

    /**
     * 0.2.30 (the «فقط با VPN» page's live card): would {@code ruleText} let the copy online with
     * what was just seen? TRUE / FALSE, or null when it cannot be told (no Usage access, exit
     * IP or country unknown). Mirrors {@link #allowedNow} without doing any network call.
     */
    public static Boolean verdict(String ruleText, boolean vpnUp, java.util.Set<String> activeApps, String ip, String country) {
        if (!vpnUp) return Boolean.FALSE;
        List<String> rules = parse(ruleText);
        if (rules.isEmpty()) return Boolean.TRUE;
        List<String> ips = new ArrayList<>(), in = new ArrayList<>(), out = new ArrayList<>(), apps = new ArrayList<>();
        for (String r : rules) {
            if (r.startsWith("app:")) apps.add(r.substring(4));
            else if (r.matches("![a-z]{2}")) out.add(r.substring(1));
            else if (r.matches("[a-z]{2}")) in.add(r);
            else ips.add(r);
        }
        boolean others = !ips.isEmpty() || !in.isEmpty() || !out.isEmpty();
        Boolean unknown = null;
        if (!apps.isEmpty()) {
            if (activeApps == null) {
                if (!others) return null;
            } else if (activeApps.size() == 1 && apps.contains(activeApps.iterator().next().toLowerCase())) {
                return Boolean.TRUE;
            } else if (!others) {
                return Boolean.FALSE;
            }
        }
        if (!ips.isEmpty()) {
            if (matches(ip, ips)) return Boolean.TRUE;
            if (ip == null) unknown = Boolean.TRUE;
        }
        if (in.isEmpty() && out.isEmpty()) return unknown != null ? null : Boolean.FALSE;
        if (country == null) return null;
        String cc = country.toLowerCase();
        return (in.isEmpty() || in.contains(cc)) && !out.contains(cc);
    }

    private static final String[] COUNTRY_ECHO = {"https://api.country.is/", "https://ipinfo.io/country"};

    /** Two-letter lowercase country of the exit IP over {@code network}, or null. */
    public static String exitCountry(Network network) {
        for (String u : COUNTRY_ECHO) {
            HttpURLConnection c = null;
            try {
                URL url = new URL(u);
                c = (HttpURLConnection) (network != null ? network.openConnection(url) : url.openConnection());
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) continue;
                StringBuilder b = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null && b.length() < 512) b.append(line);
                }
                String body = b.toString().trim();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"country\"\\s*:\\s*\"([A-Za-z]{2})\"").matcher(body);
                if (m.find()) return m.group(1).toLowerCase();
                if (body.matches("[A-Za-z]{2}")) return body.toLowerCase();
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    private static final String[] IP_ECHO = {
            "https://api.ipify.org", "https://icanhazip.com", "https://ifconfig.me/ip"};

    /**
     * The public IP the internet sees, asked over {@code network} (null = the default network).
     * In a copy's process the caller must have the native guard bypass on for its thread.
     */
    public static String exitIp(Network network) {
        for (String u : IP_ECHO) {
            HttpURLConnection c = null;
            try {
                URL url = new URL(u);
                c = (HttpURLConnection) (network != null ? network.openConnection(url) : url.openConnection());
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) continue;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = r.readLine();
                    if (line != null && line.trim().matches("[0-9a-fA-F:.]{3,45}")) return line.trim();
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return null;
    }

    /** True when a VPN network that applies to Hamzad is connected right now. */
    public static boolean vpnConnected(Context context) {
        return vpnNetwork(context) != null;
    }

    /** The connected VPN network that applies to Hamzad, or null. */
    public static Network vpnNetwork(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return n;
            }
        } catch (Throwable t) {
            Slog.w(TAG, "vpn check failed: " + t);
        }
        return null;
    }

    /**
     * 0.2.28 leak guard: while the switch is on, the copy's process is bound to the VPN network
     * itself. Traffic the VPN does not carry (IPv6 on an IPv4-only tunnel, DNS, a route the VPN
     * leaves out) then fails instead of leaving on the phone's own connection with the real IP.
     * Without a VPN the binding is cleared and the native guard refuses internet connects.
     */
    private static boolean bindTo(Context host, Network vpn) {
        try {
            ConnectivityManager cm = (ConnectivityManager) host.getSystemService(Context.CONNECTIVITY_SERVICE);
            boolean ok = cm.bindProcessToNetwork(vpn);
            Slog.i(TAG, "bound to " + (vpn == null ? "none" : "vpn " + vpn) + " ok=" + ok);
            return vpn == null || ok;
        } catch (Throwable t) {
            Slog.w(TAG, "bind failed: " + t);
            return vpn == null;
        }
    }

    private static volatile List<String> sAllowed = new ArrayList<>();
    private static Handler sHandler;
    private static final long RECHECK_MS = 60_000L;

    /** Called in a copy's process at start; does nothing when the switch is off for this copy. */
    public static void startInCopy(int slot, String pkg) {
        if (pkg == null || !effectiveOn(slot, pkg)) return;
        final Context host = BlackBoxCore.getContext();
        sAllowed = parse(effectiveText(slot, pkg));
        sVpnUp = false;
        try {
            NativeCore.setNetGuard(true, false);   // closed until the first check passes
        } catch (Throwable t) {
            Slog.w(TAG, "native guard unavailable: " + t);
            return;
        }
        HandlerThread ht = new HandlerThread("hamzad-vpnonly");
        ht.start();
        sHandler = new Handler(ht.getLooper());
        sHandler.post(() -> {
            try {
                NativeCore.setNetGuardBypass(true);   // this thread only: the exit-IP check
            } catch (Throwable ignored) {
            }
            update(host);
        });
        Slog.i(TAG, "on for " + pkg + "@" + slot + ", allowed=" + sAllowed);
        try {
            ConnectivityManager cm = (ConnectivityManager) host.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    schedule(host, 0);
                }

                @Override
                public void onLost(Network network) {
                    schedule(host, 0);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, android.net.LinkProperties lp) {
                    schedule(host, 0);
                }
            }, sHandler);
        } catch (Throwable t) {
            Slog.w(TAG, "vpn watch failed: " + t);
        }
        if (!sAllowed.isEmpty()) schedule(host, RECHECK_MS);
    }

    private static void schedule(Context host, long delay) {
        Handler h = sHandler;
        if (h == null) return;
        h.postDelayed(() -> {
            update(host);
            if (delay > 0 && !sAllowed.isEmpty()) schedule(host, RECHECK_MS);
        }, delay);
    }

    private static synchronized void update(Context host) {
        Network vpn = vpnNetwork(host);
        if (vpn == null) {
            // Block first, then drop the binding, so nothing slips out in between.
            sVpnUp = false;
            NativeCore.setNetGuard(true, false);
            bindTo(host, null);
        } else {
            boolean up = bindTo(host, vpn);
            if (up && !sAllowed.isEmpty()) {
                // 0.2.29: a VPN alone is not enough; the exit IP must be one the user allowed.
                up = allowedNow(vpn, sAllowed);
            }
            sVpnUp = up;
            NativeCore.setNetGuard(true, up);
        }
        Slog.i(TAG, "vpn=" + sVpnUp);
    }
}
