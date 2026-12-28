package com.velora.multiclone

import android.app.Activity
import android.os.Bundle
import android.util.Log
import top.niunaijun.blackbox.core.VpnOnly

/**
 * Debug-only (0.2.31): «همهٔ کلون‌های این برنامه». Sets an app-wide «فقط با VPN» rule on <pkg>,
 * makes a NEW copy of it afterwards, and checks the new copy follows the rule (and that an
 * exception, an own rule and turning the app-wide rule off behave). Logs one line under MCSMOKE:
 *   "VPNSCOPE DONE ok=true|false ..."
 */
class VpnScopeSmokeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pkg = intent.getStringExtra("pkg") ?: "com.velora.mcsmoke"
        Engine.run({
            val problems = ArrayList<String>()
            VpnOnly.setPkgOn(pkg, false, null)
            VpnOnly.setPkgOn(pkg, true, "DE NL")
            val r = Engine.addClones(applicationContext, pkg, 1)
            val s = r.created.firstOrNull() ?: error("no copy created: ${r.failed}")
            if (VpnOnly.source(s, pkg) != VpnOnly.SRC_PKG) problems.add("new copy source=${VpnOnly.source(s, pkg)}")
            if (!VpnOnly.effectiveOn(s, pkg)) problems.add("new copy not on")
            if (VpnOnly.effectiveText(s, pkg) != "DE NL") problems.add("new copy text='${VpnOnly.effectiveText(s, pkg)}'")
            VpnOnly.setOptOut(s, pkg, true)
            if (VpnOnly.effectiveOn(s, pkg)) problems.add("exception still on")
            VpnOnly.setOn(s, pkg, true, "US")
            if (VpnOnly.source(s, pkg) != VpnOnly.SRC_OWN || VpnOnly.effectiveText(s, pkg) != "US") problems.add("own rule not preferred")
            VpnOnly.setOn(s, pkg, false)
            VpnOnly.setOptOut(s, pkg, false)
            if (VpnOnly.source(s, pkg) != VpnOnly.SRC_PKG) problems.add("did not follow again")
            VpnOnly.setPkgOn(pkg, false, null)
            if (VpnOnly.effectiveOn(s, pkg)) problems.add("still on after turning the app-wide rule off")
            Engine.delete(applicationContext, com.velora.multiclone.core.Clone(pkg, s, Engine.appLabel(applicationContext, pkg)))
            Log.i("MCSMOKE", "VPNSCOPE DONE ok=${problems.isEmpty()} slot=$s problems=$problems")
        }) { result ->
            result.exceptionOrNull()?.let { Log.i("MCSMOKE", "VPNSCOPE DONE ok=false error=${CrashLog.stack(it)}") }
            finish()
        }
    }
}
