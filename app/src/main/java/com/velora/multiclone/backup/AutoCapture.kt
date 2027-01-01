package com.velora.multiclone.backup

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.Engine
import com.velora.multiclone.EngineKeepService
import com.velora.multiclone.core.Clone
import com.velora.multiclone.core.backup.BackupManifest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.niunaijun.blackbox.core.softks.HwOpCache

/**
 * bridge 0.2.36e (owner 1 Jan 2027: «فعالش کن نسخه قدیمی پشتیبانی کنم همه رو خودش ذخیره کن بعد توی
 * نسخه جدید بازیابی کنم»): «پشتیبان‌گیری الان» does «ضبط کلید» by itself for every copy whose keys are
 * in the phone's chip (own chip keys, the shared pre-0.2.9 key, or maybe the shared key), then writes
 * the backup. Per copy, one at a time:
 *  1. «ضبط کلید» on (KeyMove.setCapture: the copy is stopped first, full restore on);
 *  2. the copy is opened and left in front until its chip operations stop coming (records file
 *     rewritten; 5 s after the last one), at most [MAX_OPEN_MS]; none within [FIRST_OP_MS] = nothing seen;
 *  3. Hamzad's screen is brought back to front, then the copy is stopped (force-stop of its processes);
 *  4. nothing seen and the copy still has chip keys: most likely signed out. The screen asks
 *     «این نسخه خارج شده، وارد شو و بعد «ادامه» رو بزن» and waits; «ادامه» opens it once more the
 *     same way (a sign-in made meanwhile is recorded too, or its new keys are already software).
 * Skip / cancel at any time. After the last copy: SafeBackupService.backupNow (the same backup as
 * before, records encrypted in it as in 0.2.36d). The state lives here (main process), the screen
 * (SafeBackupActivity) only shows it. Log tag HamzadAutoCapture, lines "AUTOCAP ..." (CI reads them).
 */
object AutoCapture {
    private const val TAG = "HamzadAutoCapture"
    private const val FIRST_OP_MS = 30_000L
    private const val QUIET_MS = 5_000L
    private const val MAX_OPEN_MS = 60_000L
    private const val FRONT_SETTLE_MS = 1_500L

    enum class Phase { IDLE, RECORDING, SIGN_IN, BACKING_UP, DONE, CANCELLED, FAILED }
    enum class Outcome { RECORDED, NO_CHIP, SIGNED_IN, SKIPPED, LAUNCH_FAILED }
    enum class Action { CONTINUE, SKIP, CANCEL }

    class Item(val clone: Clone) {
        @Volatile var outcome: Outcome? = null
        @Volatile var recorded: Int = 0
    }

    class State(
        val phase: Phase,
        val items: List<Item>,
        val index: Int,
        val backup: SafeBackupService.BackupOutcome? = null,
        val error: Throwable? = null,
    ) {
        val current: Item? get() = items.getOrNull(index)
    }

    @Volatile var state: State = State(Phase.IDLE, emptyList(), -1)
        private set

    val running: Boolean get() = state.phase in setOf(Phase.RECORDING, Phase.SIGN_IN, Phase.BACKING_UP)

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val lock = java.lang.Object()
    private var pending: Action? = null

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }

    private fun publish(s: State) {
        state = s
        val c = s.current
        Log.i(TAG, "AUTOCAP phase=${s.phase} index=${s.index + 1} of=${s.items.size}" +
            " copy=${c?.let { "${it.clone.packageName}@${it.clone.slot}" } ?: "-"} results=" +
            s.items.joinToString(",", "[", "]") { "${it.clone.packageName}@${it.clone.slot}:${it.outcome ?: "-"}:${it.recorded}" } +
            (s.backup?.let { " backup=ok copies=${it.manifest.clones.size} written=${it.sync.written.joinToString("+")}" } ?: "") +
            (s.error?.let { " error=${it.javaClass.simpleName}:${(it.message ?: "").replace(' ', '_').take(200)}" } ?: ""))
        main.post { for (l in listeners) runCatching { l() } }
    }

    /** Copies that keep a key in the phone's chip (the ones «ضبط کلید» is for). Off the UI thread. */
    fun candidates(c: Context): List<Clone> =
        KeyMove.status(BackupService.listClones(c)).filter { it.hasChipKeys }.map { it.clone }

    /** Starts the run for [clones] (no-op while one runs). */
    fun start(c: Context, clones: List<Clone>) {
        val app = c.applicationContext
        synchronized(lock) {
            if (running) return
            pending = null
            publish(State(Phase.RECORDING, clones.map { Item(it) }, 0))
        }
        Thread({ runAll(app) }, "hamzad-auto-capture").start()
    }

    /** «ادامه» / «رد کردن این نسخه» / «لغو». */
    fun act(a: Action) {
        Log.i(TAG, "AUTOCAP action=$a phase=${state.phase}")
        synchronized(lock) { pending = a; lock.notifyAll() }
    }

    /** Back to the normal screen after the end (done / cancelled / failed). */
    fun dismiss() {
        if (!running) publish(State(Phase.IDLE, emptyList(), -1))
    }

    /** «باز کردن نسخه» on the sign-in prompt: opens the waiting copy so the owner can sign in. */
    fun openForSignIn(c: Context) {
        val item = state.current ?: return
        if (state.phase != Phase.SIGN_IN) return
        val app = c.applicationContext
        EngineKeepService.start(app)
        Engine.run({ Engine.launch(app, item.clone) }) { r ->
            Log.i(TAG, "AUTOCAP open-for-sign-in copy=${item.clone.packageName}@${item.clone.slot} ok=${r.getOrNull()}")
        }
    }

    private fun take(): Action? = synchronized(lock) { pending.also { pending = null } }

    private fun waitAction(): Action = synchronized(lock) {
        while (pending == null) lock.wait()
        pending!!.also { pending = null }
    }

    private class Cancelled : RuntimeException()

    private fun runAll(app: Context) {
        val items = state.items
        try {
            for (i in items.indices) {
                val item = items[i]
                publish(State(Phase.RECORDING, items, i))
                var seen = openAndRecord(app, item)
                if (seen == null) { item.outcome = Outcome.SKIPPED; continue }
                if (seen == false && item.outcome == null) {
                    val still = runCatching { KeyMove.status(listOf(item.clone)).first().hasChipKeys }.getOrDefault(true)
                    if (!still) {
                        item.outcome = Outcome.NO_CHIP
                    } else {
                        // most likely signed out: the owner signs in himself, then «ادامه»
                        publish(State(Phase.SIGN_IN, items, i))
                        when (waitAction()) {
                            Action.CANCEL -> throw Cancelled()
                            Action.SKIP -> { runCatching { KeyMove.stopCopy(item.clone) }; item.outcome = Outcome.SKIPPED; continue }
                            Action.CONTINUE -> {
                                publish(State(Phase.RECORDING, items, i))
                                seen = openAndRecord(app, item)
                                if (seen == null) { item.outcome = Outcome.SKIPPED; continue }
                                if (item.outcome == null) item.outcome = if (seen) Outcome.RECORDED else Outcome.SIGNED_IN
                            }
                        }
                    }
                } else if (item.outcome == null) {
                    item.outcome = Outcome.RECORDED
                }
                item.recorded = HwOpCache.count(item.clone.slot, item.clone.packageName)
            }
            publish(State(Phase.BACKING_UP, items, items.size - 1))
            val o = SafeBackupService.backupNow(app, BackupManifest.KIND_MANUAL)
            publish(State(Phase.DONE, items, items.size - 1, backup = o))
        } catch (_: Cancelled) {
            state.current?.let { runCatching { KeyMove.stopCopy(it.clone) } }
            publish(State(Phase.CANCELLED, items, state.index))
        } catch (t: Throwable) {
            CrashLog.record("auto capture", t)
            publish(State(Phase.FAILED, items, state.index, error = t))
        }
        bringFront(app)
    }

    /**
     * One open of [item] with «ضبط کلید» on. true = chip operations were recorded, false = none seen,
     * null = skipped by the owner. Throws [Cancelled]. The copy is stopped when it returns.
     */
    private fun openAndRecord(app: Context, item: Item): Boolean? {
        val c = item.clone
        KeyMove.setCapture(c, true) // stops the copy first: only this copy is opened, fresh
        val before = KeyMove.recordStamp(c)
        EngineKeepService.start(app)
        val ok = onEngine { Engine.launch(app, c) } ?: false
        Log.i(TAG, "AUTOCAP open copy=${c.packageName}@${c.slot} ok=$ok")
        if (!ok) {
            item.outcome = Outcome.LAUNCH_FAILED
            runCatching { KeyMove.stopCopy(c) }
            return false
        }
        val t0 = SystemClock.elapsedRealtime()
        var last = before
        var lastChange = -1L
        var action: Action? = null
        while (true) {
            Thread.sleep(500)
            action = take()
            if (action == Action.CANCEL || action == Action.SKIP) break
            val now = SystemClock.elapsedRealtime()
            val st = KeyMove.recordStamp(c)
            if (st != last) { last = st; lastChange = now }
            if (lastChange >= 0 && now - lastChange >= QUIET_MS) break
            if (lastChange < 0 && now - t0 >= FIRST_OP_MS) break
            if (now - t0 >= MAX_OPEN_MS) break
        }
        // Hamzad in front again while the copy (same uid) is still visible, then the copy is stopped
        bringFront(app)
        Thread.sleep(FRONT_SETTLE_MS)
        runCatching { KeyMove.stopCopy(c) }.onFailure { CrashLog.record("auto capture stop", it) }
        Log.i(TAG, "AUTOCAP stopped copy=${c.packageName}@${c.slot} seen=${lastChange >= 0} ms=${SystemClock.elapsedRealtime() - t0}")
        if (action == Action.CANCEL) throw Cancelled()
        if (action == Action.SKIP) return null
        return lastChange >= 0
    }

    private fun <T> onEngine(task: () -> T): T? {
        val latch = CountDownLatch(1)
        var out: Result<T>? = null
        Engine.run(task) { out = it; latch.countDown() }
        latch.await(120, TimeUnit.SECONDS)
        out?.exceptionOrNull()?.let { CrashLog.record("auto capture launch", it) }
        return out?.getOrNull()
    }

    private fun bringFront(app: Context) {
        runCatching {
            app.startActivity(Intent(app, SafeBackupActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure { Log.w(TAG, "bring to front: $it") }
    }
}
