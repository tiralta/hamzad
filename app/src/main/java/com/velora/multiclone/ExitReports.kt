package com.velora.multiclone

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import com.velora.multiclone.core.CopyProcesses
import com.velora.multiclone.core.NativeCrash
import com.velora.multiclone.core.ProblemReports
import com.velora.multiclone.core.Tombstone
import java.io.InputStream

/**
 * 0.2.20 (owner: every problem is reported automatically). On each start of Hamzad's main process
 * and in the hourly report job, Android's exit history (ActivityManager.getHistoricalProcessExitReasons,
 * Android 11+; nothing on 8-10) is read; the exits newer than the last one handled that
 * [ProblemReports.classify] reports (ANR, native crash, crash, initialization failure, excessive
 * resource use, low-memory / other kills of ":black" or of a foreground copy process) are saved as
 * pending reports and sent like crashes ([CrashReporter]): with the ANR trace's main thread or the
 * native tombstone's digest, redacted. A crash whose Java stack the crash handler already saved is
 * not reported twice.
 */
object ExitReports {
    private const val TAG = "MultiCloneReport"
    private const val PREFS = "problem_reports"
    private const val KEY_LAST = "exits_last_seen"
    private const val MAX_TRACE_BYTES = 512 * 1024
    /** 0.2.36: a tombstone keeps the process's log after its memory map; read far enough for it. */
    private const val MAX_NATIVE_BYTES = 4 * 1024 * 1024
    private const val TOMB_TAG = "MultiCloneTomb"

    @Synchronized
    fun scan(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val app = context.applicationContext
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val infos: List<ApplicationExitInfo> = runCatching { am.getHistoricalProcessExitReasons(app.packageName, 0, 0) }
            .getOrDefault(emptyList())
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = if (prefs.contains(KEY_LAST)) prefs.getLong(KEY_LAST, 0L) else null
        val exits = infos.map {
            ProblemReports.Exit(it.pid, it.processName, it.reason, it.importance, it.timestamp, it.description, it.status)
        }
        val dataDir = app.applicationInfo.dataDir
        val now = System.currentTimeMillis()
        val todo = ProblemReports.newExits(exits, last, now, app.packageName, CrashReporter.javaCrashPids(dataDir))
        if (todo.isNotEmpty()) {
            val procs = runCatching { EngineRestore.procsFile(app).takeIf { it.exists() }?.readLines() }.getOrNull().orEmpty()
            val log = CrashLog.read()
            for ((e, kind) in todo) {
                runCatching {
                    val info = infos.firstOrNull { it.pid == e.pid && it.timestamp == e.timestamp }
                    val copyApp = if (ProblemReports.role(e.processName, app.packageName) == ProblemReports.Role.COPY)
                        CopyProcesses.appFor(e.pid, procs)?.packageName else null
                    var trace: String? = null
                    var digest: List<String> = emptyList()
                    when (kind) {
                        ProblemReports.Kind.ANR -> trace = read { info?.traceInputStream }
                            ?.let { ProblemReports.anrExcerpt(String(it, Charsets.UTF_8)) }
                        ProblemReports.Kind.NATIVE -> {
                            // 0.2.36: the tombstone read as its protobuf (signal, abort message,
                            // the crashing thread's frames, the process's last log lines); the old
                            // string digest only when it is not one (Android 11 text tombstones)
                            val bytes = read(MAX_NATIVE_BYTES) { info?.traceInputStream }
                            val tomb = Tombstone.parse(bytes)
                            if (tomb != null) {
                                digest = Tombstone.signatureLines(tomb)
                                trace = Tombstone.text(tomb)
                            } else {
                                digest = bytes?.let { NativeCrash.digest(it) }.orEmpty()
                                // 0.2.36: no tombstone protobuf (the system wrote none, Android 11
                                // text): readable text as it is, else the string digest
                                val text = NativeCrash.readableText(bytes)
                                trace = text ?: digest.joinToString("\n").ifEmpty { null }
                                Log.i(TAG, "native trace not a tombstone: head=" + bytes?.take(16)?.joinToString("") { "%02x".format(it) })
                            }
                            Log.i(TAG, "native tombstone ${e.processName} pid=${e.pid}: parsed=${tomb != null} bytes=${bytes?.size ?: 0}" +
                                (tomb?.let { " signal=${it.signalName} thread=\"${it.crashing?.name}\" frames=${it.crashing?.frames?.size ?: 0} threads=${it.threads.size} logs=${it.logs.size}" } ?: ""))
                            // debug builds (CI smoke): the whole text, so the smoke can check it
                            if (BuildConfig.DEBUG) trace?.lineSequence()?.forEach { Log.i(TOMB_TAG, it) }
                        }
                        else -> Unit
                    }
                    val p = ProblemReports.exitPending(kind, e, app.packageName, copyApp, trace, digest,
                        CrashReporter.utc(e.timestamp), log, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
                    CrashReporter.saveReport(dataDir, p)
                    Log.i(TAG, "exit report saved: ${kind.label} ${e.processName} reason=${e.reason} sig=${p.sig}")
                }.onFailure { Log.w(TAG, "exit report failed", it) }
            }
        }
        ProblemReports.nextLastSeen(exits, last)?.let { prefs.edit().putLong(KEY_LAST, it).commit() }
    }

    /** At most [MAX_TRACE_BYTES] of a trace (an ANR trace can be megabytes). */
    private fun read(max: Int = MAX_TRACE_BYTES, open: () -> InputStream?): ByteArray? = runCatching {
        open()?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (out.size() < max) {
                val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()
}

/**
 * 0.2.20: non-fatal problems (engine restore failed / gave up, a copy that does not launch, the app
 * picker empty after the engine answered) are reported automatically like crashes, label
 * `nonfatal`. Any process; never throws.
 */
object NonFatal {
    fun report(context: Context, event: String, detail: String) {
        runCatching {
            val app = context.applicationContext
            Log.w("MultiCloneReport", "non-fatal $event: ${detail.lineSequence().firstOrNull()}")
            val p = ProblemReports.nonFatalPending(event, detail, CrashLog.processName(), System.currentTimeMillis(),
                CrashLog.read(), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
            CrashReporter.saveReport(app.applicationInfo.dataDir, p)
            // WorkManager lives in the main process; elsewhere the hourly job picks it up
            if (CrashLog.processName() == app.packageName) CrashReporter.schedule(app)
        }
    }
}
