package com.velora.multiclone.backup

import android.content.Context
import com.velora.multiclone.core.backup.BackupManifest
import com.velora.multiclone.core.backup.LoginRisk
import top.niunaijun.blackbox.core.softks.FullRestore
import java.io.File

/**
 * 0.2.44 (owner 31 Dec, report #75 had no restore summary): the last restore's per-copy summary is
 * kept on the phone and goes into every manual report («آخرین بازیابی»), with the live key state of
 * each copy (keys in this phone's chip and why, keys a restored copy looked for in vain). The
 * automatic result report of each restore now has its own signature (it was folded into the
 * previous restore's report by the hourly dedupe, so the owner's successful restore never arrived).
 * Package names, slots and counts only.
 */
object RestoreSummary {
    private fun file(c: Context) = File(c.filesDir, "last-restore.txt")
    private fun loginsFile(c: Context) = File(c.filesDir, "restore-logins.txt")

    fun save(c: Context, text: String, restored: List<BackupManifest.Entry>, slotOf: (BackupManifest.Entry) -> Int?) {
        runCatching { file(c).writeText(text) }
        runCatching {
            val lines = LoginRisk.lines(restored)
            // keyed by where the copy is now (package@targetSlot)
            val now = lines.mapNotNull { l ->
                val (key, rs) = LoginRisk.parse(l) ?: return@mapNotNull null
                val e = restored.firstOrNull { it.key == key } ?: return@mapNotNull null
                val slot = slotOf(e) ?: return@mapNotNull null
                "${e.packageName}@$slot\t" + rs.joinToString(",")
            }
            loginsFile(c).writeText(now.joinToString("\n"))
        }
    }

    /** Copies (package@slot) of the last restore that may ask for one sign-in, with the reasons (saved + seen at run time). */
    fun loginRisks(c: Context): List<Pair<String, List<LoginRisk.Reason>>> {
        val saved = runCatching { loginsFile(c).takeIf { it.isFile }?.readLines() }.getOrNull().orEmpty()
            .mapNotNull { LoginRisk.parse(it) }.toMap().toMutableMap()
        // a restored copy that asked for a key it did not get (live)
        for (k in restoredKeys(c)) {
            val pkg = k.substringBeforeLast('@'); val slot = k.substringAfterLast('@').toIntOrNull() ?: continue
            if (FullRestore.missing(slot, pkg).isNotEmpty()) {
                saved[k] = (saved[k].orEmpty() + LoginRisk.Reason.MISSING).distinct()
            }
        }
        return saved.entries.map { it.key to it.value }.sortedBy { it.first }
    }

    private fun restoredKeys(c: Context): List<String> = runCatching {
        val root = FullRestore.root()
        root.listFiles()?.filter { it.name.all(Char::isDigit) }?.flatMap { s ->
            s.listFiles()?.filter { File(it, FullRestore.RESTORED).isFile }?.map { "${it.name}@${s.name}" }.orEmpty()
        }.orEmpty()
    }.getOrDefault(emptyList())

    /** «آخرین بازیابی» for reports: the saved summary + each copy's key state now. */
    fun reportText(c: Context): String {
        val sb = StringBuilder()
        sb.append(runCatching { file(c).takeIf { it.isFile }?.readText() }.getOrNull() ?: "(بازیابی‌ای ثبت نشده)")
        val risks = loginRisks(c)
        if (risks.isNotEmpty()) {
            sb.append("\nmay need one sign-in: ").append(risks.joinToString("; ") { "${it.first}=${it.second.joinToString("+")}" })
        }
        runCatching {
            val root = FullRestore.root()
            val lines = ArrayList<String>()
            root.listFiles()?.filter { it.name.all(Char::isDigit) }?.sortedBy { it.name.toInt() }?.forEach { s ->
                s.listFiles()?.sortedBy { it.name }?.forEach { d ->
                    val slot = s.name.toInt(); val pkg = d.name
                    val routes = FullRestore.routes(slot, pkg)
                    val real = routes.values.filter { it.startsWith("REAL") }.map { it.substringAfter('\t') }
                    val soft = routes.values.count { it.startsWith("SOFTWARE") }
                    val missing = FullRestore.missing(slot, pkg).size
                    val legacy = FullRestore.legacyUsed(slot, pkg).size
                    if (real.isNotEmpty() || missing > 0 || legacy > 0 || soft > 0) {
                        lines += "$pkg@$slot softKeys=${FullRestore.liveKeys(slot, pkg)} newSoft=$soft chip=${real.size}" +
                            (if (real.isNotEmpty()) "(" + real.distinct().joinToString("|").take(160) + ")" else "") +
                            " legacy=$legacy missingAfterRestore=$missing restored=${FullRestore.isRestored(slot, pkg)}"
                    }
                }
            }
            if (lines.isNotEmpty()) sb.append("\n-- keys now --\n").append(lines.joinToString("\n"))
        }
        return sb.toString()
    }
}
