package com.velora.multiclone.backup

import android.os.Looper
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.Engine
import com.velora.multiclone.core.Clone
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.core.softks.FullRestore
import top.niunaijun.blackbox.core.softks.HwOpCache
import top.niunaijun.blackbox.utils.KeystoreNamespace

/**
 * bridge 0.2.36d (owner 1 Jan 2027): getting copies whose sign-in key sits in this phone's chip
 * (Hark copies made before 0.2.9 use one shared, un-namespaced key there) ready for the move to
 * Tiralta Hamzad, without the chip key (which can never leave the phone).
 *
 *  - «ضبط کلید» ([setCapture]): the copy's own keystore proxy records each operation the copy runs
 *    with a chip key (HwOpCache); the owner opens the copy once, already signed in; the records go
 *    into «پشتیبان امن», and Tiralta Hamzad 0.2.45+ answers those operations after the restore with
 *    no sign-in at all. Full restore is turned on with it (new keys go to software).
 *  - «ساخت دوباره‌ی کلیدهای ورود» ([rekey], fallback): full restore on, the copy's OWN chip keys deleted,
 *    the shared pre-0.2.9 keys hidden from this copy only (never deleted: other copies may use them),
 *    nothing else of the copy touched. The app asks for its login once, here in the old app; the new
 *    keys are made in software and the backup carries them.
 * Everything blocks: call it from a background thread.
 */
object KeyMove {
    private const val TAG = "HamzadKeyMove"
    /** The host's own key (BackupPrefs); never one of a copy's. */
    private val HOST_ALIASES = setOf("multiclone_backup_cache_v1")

    data class Status(
        val clone: Clone,
        /** Chip keys of this copy itself (namespaced, not hidden). */
        val own: Int,
        /** Shared pre-0.2.9 chip keys this copy was seen using. */
        val legacy: List<String>,
        /** Shared pre-0.2.9 keys exist and this copy has not run since this version could notice: it may use one. */
        val maybeLegacy: Boolean,
        /** Recorded chip operations («ضبط کلید»). */
        val recorded: Int,
        val capturing: Boolean,
    ) {
        val hasChipKeys: Boolean get() = own > 0 || legacy.isNotEmpty() || maybeLegacy
    }

    private fun realAliases(): List<String> = runCatching {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        ks.aliases().toList()
    }.onFailure { Log.w(TAG, "keystore aliases", it) }.getOrDefault(emptyList())

    /** The shared un-namespaced keys on this phone (made by copies before 0.2.9), not Hamzad's own. */
    private fun legacyAliases(all: List<String>) = all.filter { KeystoreNamespace.isLegacy(it) && it !in HOST_ALIASES }

    private fun hiddenFile(c: Clone) = File(File(BEnvironment.getDataDir(c.packageName, c.slot), "no_backup"), ".hamzad_keystore_legacy_deleted")

    fun status(clones: List<Clone>): List<Status> {
        val all = realAliases()
        val legacyOnPhone = legacyAliases(all).isNotEmpty()
        return clones.map { c ->
            val hidden = KeystoreNamespace.HiddenLegacy(hiddenFile(c)).get()
            val own = all.count { a ->
                val o = KeystoreNamespace.owner(a)
                o != null && o[0] == c.slot.toString() && o[1] == c.packageName &&
                    runCatching { !FullRestore.store(c.slot, c.packageName).isHiddenReal(o[2]) }.getOrDefault(true)
            }
            val legacy = FullRestore.legacyUsed(c.slot, c.packageName).filter { it !in hidden }
            val dir = FullRestore.dir(c.slot, c.packageName)
            val seen = File(dir, FullRestore.ROUTES).isFile || FullRestore.liveKeys(c.slot, c.packageName) > 0 ||
                File(dir, FullRestore.LEGACY).isFile
            val allHidden = legacyAliases(all).all { it in hidden }
            Status(
                c, own, legacy,
                maybeLegacy = legacyOnPhone && legacy.isEmpty() && !seen && !allHidden,
                recorded = HwOpCache.count(c.slot, c.packageName),
                capturing = HwOpCache.captureOn(c.slot, c.packageName),
            )
        }
    }

    /** Stops every process of [c] (waits up to 60 s). Off the UI thread. */
    fun stopCopy(c: Clone) = stop(c)

    /** bridge 0.2.36e: changes whenever the copy records a chip operation (the records file is rewritten). */
    fun recordStamp(c: Clone): String {
        val f = File(FullRestore.dir(c.slot, c.packageName), HwOpCache.FILE)
        return if (f.isFile) "${f.lastModified()}:${f.length()}" else "-"
    }

    private fun stop(c: Clone) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "key move on the UI thread" }
        val latch = CountDownLatch(1)
        Engine.run({ runCatching { BlackBoxCore.get().stopPackage(c.packageName, c.slot) } }) { latch.countDown() }
        latch.await(60, TimeUnit.SECONDS)
    }

    /** «ضبط کلید» on/off for [c] (on also turns full restore on). The copy restarts so its keys are seen fresh. */
    fun setCapture(c: Clone, on: Boolean) {
        stop(c)
        if (on) FullRestore.setOn(c.slot, c.packageName, true)
        HwOpCache.setCapture(c.slot, c.packageName, on)
        Log.i(TAG, "capture ${c.packageName}@${c.slot} -> $on")
    }

    data class Rekeyed(val deleted: Int, val hidden: Int, val failed: Int)

    /** «ساخت دوباره‌ی کلیدهای ورود» for [c]: see the class comment. Only this copy's keys. */
    fun rekey(c: Clone): Rekeyed {
        stop(c)
        FullRestore.setOn(c.slot, c.packageName, true)
        val all = realAliases()
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        var deleted = 0
        var failed = 0
        for (a in all) {
            val o = KeystoreNamespace.owner(a) ?: continue
            if (o[0] != c.slot.toString() || o[1] != c.packageName) continue
            // exactly this copy's prefix (owner() parsed it): never another copy's or Hamzad's key
            if (!a.startsWith(KeystoreNamespace(c.slot, c.packageName).prefix())) continue
            runCatching { ks.deleteEntry(a); deleted++ }.onFailure { failed++; CrashLog.record("rekey delete ${c.packageName}@${c.slot}", it) }
        }
        // the shared pre-0.2.9 keys: hidden from this copy only (lookups, listings, deletes all honour it)
        val h = KeystoreNamespace.HiddenLegacy(hiddenFile(c))
        var hidden = 0
        for (a in legacyAliases(all) + FullRestore.legacyUsed(c.slot, c.packageName)) if (h.add(a)) hidden++
        // any real key this copy deleted earlier stays hidden; the chip notes go (nothing in the chip any more)
        FullRestore.forgetChipNotes(c.slot, c.packageName)
        runCatching { HwOpCache.clear(c.slot, c.packageName) }
        Log.i(TAG, "rekey ${c.packageName}@${c.slot}: deleted=$deleted hidden=$hidden failed=$failed")
        if (failed > 0 && deleted == 0) throw IOException("keystore delete failed")
        return Rekeyed(deleted, hidden, failed)
    }
}
