package com.velora.multiclone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.velora.multiclone.core.Clone
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors

/**
 * 0.2.34 (owner 2026-12-30: Chrome inside a copy does not open google.com, even with the VPN on;
 * a page that does not load is no crash, so nothing was reported). Every process of every copy
 * runs as Hamzad's own Linux uid, so what Hamzad's uid can reach is what a copy can reach: a
 * VPN app that tunnels only chosen apps (split tunnelling / per-app proxy) carries the phone's
 * real Chrome but not Hamzad, and every copy then talks to the internet without the VPN.
 *
 * After a copy is launched (at most once per 30 minutes) Hamzad's main process checks, on its own
 * uid: does a VPN apply to Hamzad (active network has TRANSPORT_VPN), is any VPN up on the phone,
 * private DNS, DNS answer for www.google.com, TCP 443, HTTPS https://www.google.com/generate_204,
 * and https://example.com as the control. When Google does not answer while the phone has a
 * network, a non-fatal report `copy-network-failed` goes out with those facts (and the copy's
 * «فقط با VPN» rule). Every result is also noted in the crash log, so «گزارش خطا» carries it.
 * Never throws; never runs on the caller's thread.
 */
object NetCheck {
    const val EVENT = com.velora.multiclone.core.ProblemReports.Event.NETWORK_FAILED
    private const val PREFS = "netcheck"
    private const val MIN_GAP_MS = 30 * 60_000L
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "hamzad-netcheck").apply { isDaemon = true } }

    fun afterLaunch(context: Context, clone: Clone) {
        runCatching {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (now - prefs.getLong("last", 0L) < MIN_GAP_MS) return
            prefs.edit().putLong("last", now).apply()
            exec.execute { runCatching { check(app, clone) } }
        }
    }

    private fun check(app: Context, clone: Clone) {
        Thread.sleep(8_000)   // let the copy start (and a VPN-only copy bind) first
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val lp = active?.let { cm.getLinkProperties(it) }
        if (active == null || caps == null) return  // no network at all: nothing to tell
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cell")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("vpn")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("eth")
        }
        val vpnForHamzad = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val vpnAnywhere = runCatching {
            cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        }.getOrDefault(false)
        val privDns = if (Build.VERSION.SDK_INT >= 28 && lp != null)
            "active=${lp.isPrivateDnsActive} server=${lp.privateDnsServerName ?: "-"}" else "-"
        val dnsServers = lp?.dnsServers?.size ?: 0
        val vpnOnly = runCatching {
            top.niunaijun.blackbox.core.VpnOnly.effectiveOn(clone.slot, clone.packageName)
        }.getOrDefault(false)

        val gDns = dns("www.google.com")
        val gTcp = tcp("www.google.com", 443)
        val gHttp = http("https://www.google.com/generate_204")
        val cHttp = http("https://example.com/")
        val googleOk = gHttp.startsWith("http 2") || gHttp.startsWith("http 3")
        val controlOk = cHttp.startsWith("http 2") || cHttp.startsWith("http 3")

        val facts = buildString {
            append("copy: ${clone.packageName}@${clone.slot}  «فقط با VPN»: ${if (vpnOnly) "on" else "off"}\n")
            append("network (Hamzad uid = every copy): ${transports.joinToString("+")}  validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n")
            append("VPN applies to Hamzad: $vpnForHamzad  VPN up on the phone: $vpnAnywhere\n")
            append("private DNS: $privDns  DNS servers: $dnsServers\n")
            append("www.google.com dns: $gDns\n")
            append("www.google.com tcp 443: $gTcp\n")
            append("https://www.google.com/generate_204: $gHttp\n")
            append("https://example.com/: $cHttp")
        }
        CrashLog.note("net check: google=${if (googleOk) "ok" else "FAILED"} control=${if (controlOk) "ok" else "FAILED"}\n$facts")
        if (googleOk) return
        val first = when {
            !controlOk -> "no internet from Hamzad's uid (copies) while the phone has a network"
            vpnAnywhere && !vpnForHamzad -> "Google unreachable from copies; the VPN is up but does not carry Hamzad"
            else -> "Google unreachable from copies (other sites answer)"
        }
        NonFatal.report(app, EVENT, "$first\n$facts")
    }

    private fun dns(host: String): String = runCatching {
        val t0 = System.nanoTime()
        val a = InetAddress.getAllByName(host)
        "${a.size} addr (${a.take(3).joinToString { it.hostAddress ?: "?" }}) ${ms(t0)}"
    }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }

    private fun tcp(host: String, port: Int): String = runCatching {
        val t0 = System.nanoTime()
        Socket().use { it.connect(InetSocketAddress(host, port), 6_000) }
        "ok ${ms(t0)}"
    }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }

    private fun http(u: String): String {
        var c: HttpURLConnection? = null
        return runCatching {
            val t0 = System.nanoTime()
            c = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000; readTimeout = 8_000; useCaches = false; instanceFollowRedirects = false
            }
            "http ${c!!.responseCode} ${ms(t0)}"
        }.getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message}" }.also { runCatching { c?.disconnect() } }
    }

    private fun ms(t0: Long) = "${(System.nanoTime() - t0) / 1_000_000}ms"
}
