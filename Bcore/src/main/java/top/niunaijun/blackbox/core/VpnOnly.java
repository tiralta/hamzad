package top.niunaijun.blackbox.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import java.io.File;
import java.io.IOException;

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

    public static void setOn(int slot, String pkg, boolean on) throws IOException {
        File f = flag(slot, pkg);
        if (on) {
            File p = f.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("mkdirs " + p);
            if (!f.isFile() && !f.createNewFile()) throw new IOException("create " + f);
        } else if (f.exists() && !f.delete()) {
            throw new IOException("delete " + f);
        }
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

    /** Called in a copy's process at start; does nothing when the switch is off for this copy. */
    public static void startInCopy(int slot, String pkg) {
        if (pkg == null || !isOn(slot, pkg)) return;
        Context host = BlackBoxCore.getContext();
        Network vpn = vpnNetwork(host);
        // Internet only when the process is really bound to the VPN (no leak around it).
        sVpnUp = vpn != null && bindTo(host, vpn);
        try {
            NativeCore.setNetGuard(true, sVpnUp);
        } catch (Throwable t) {
            Slog.w(TAG, "native guard unavailable: " + t);
            return;
        }
        Slog.i(TAG, "on for " + pkg + "@" + slot + ", vpn=" + sVpnUp);
        try {
            ConnectivityManager cm = (ConnectivityManager) host.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    update(host);
                }

                @Override
                public void onLost(Network network) {
                    update(host);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    update(host);
                }
            });
        } catch (Throwable t) {
            Slog.w(TAG, "vpn watch failed: " + t);
        }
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
            sVpnUp = up;
            NativeCore.setNetGuard(true, up);
        }
        Slog.i(TAG, "vpn=" + sVpnUp);
    }
}
