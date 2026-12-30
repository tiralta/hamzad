package com.velora.multiclone

import android.app.ActivityManager
import android.os.Binder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.velora.multiclone.core.BinderTraffic
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

/**
 * 0.2.36: watches the outgoing binder calls of a copy process (and of the engine ":black"), for
 * the copies Android ends for "excessive binder traffic during cached" (hamzad-reports #6, #13,
 * #56) and the engine's slow answers. Uses Binder.setProxyTransactListener (Android 11+, a
 * system API reached through the hidden-API exemption the process already has): every
 * BinderProxy.transact of the process reports its start and end. [BinderTraffic] counts them;
 * at most one note every 10 minutes goes into Hamzad's local log (CrashLog), which is sent with
 * the next report. Never throws into a call; any failure turns the watch off.
 */
object BinderWatch {
    private const val TAG = "MultiCloneBinder"
    private val traffic = BinderTraffic()
    private val busy = ThreadLocal<Boolean>()
    @Volatile private var on = false
    @Volatile private var label = ""
    @Volatile private var lastCheck = 0L
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "hz-binder-watch").apply { isDaemon = true } }

    fun install(processLabel: String) {
        if (Build.VERSION.SDK_INT < 30 || on) return
        runCatching {
            val listener = Class.forName("android.os.Binder\$ProxyTransactListener")
            val handler = InvocationHandler { proxy, method, args -> handle(proxy, method.name, args) }
            val instance = Proxy.newProxyInstance(BinderWatch::class.java.classLoader, arrayOf(listener), handler)
            label = processLabel
            on = true
            Binder::class.java.getMethod("setProxyTransactListener", listener).invoke(null, instance)
            Log.i(TAG, "binder watch on in $processLabel")
        }.onFailure {
            on = false
            Log.w(TAG, "binder watch not available: $it")
        }
    }

    private fun handle(proxy: Any, name: String, args: Array<out Any?>?): Any? {
        when (name) {
            "onTransactStarted" -> {
                if (!on || busy.get() == true) return null
                return try {
                    busy.set(true)
                    val now = SystemClock.elapsedRealtime()
                    if (traffic.onCall(now)) traffic.onSample(BinderTraffic.keyOf(stackFrames()))
                    if (now - lastCheck > 30_000) {
                        lastCheck = now
                        writer.execute { writeNote() }
                    }
                    now
                } catch (t: Throwable) {
                    off(t); null
                } finally {
                    busy.set(false)
                }
            }
            "onTransactEnded" -> {
                val start = args?.getOrNull(0) as? Long ?: return null
                if (!on || busy.get() == true) return null
                try {
                    busy.set(true)
                    val ms = SystemClock.elapsedRealtime() - start
                    if (ms >= traffic.slowMs) traffic.onSlow(BinderTraffic.keyOf(stackFrames()), ms)
                } catch (t: Throwable) {
                    off(t)
                } finally {
                    busy.set(false)
                }
                return null
            }
            "hashCode" -> return System.identityHashCode(proxy)
            "equals" -> return proxy === args?.getOrNull(0)
            "toString" -> return "HamzadBinderWatch"
        }
        return null
    }

    private fun stackFrames(): List<String> = Thread.currentThread().stackTrace.map { it.className + "." + it.methodName }

    private fun off(t: Throwable) {
        on = false
        Log.w(TAG, "binder watch off: $t")
    }

    /** On the writer thread (its own binder calls are not counted). */
    private fun writeNote() {
        busy.set(true)
        runCatching {
            val now = SystemClock.elapsedRealtime()
            val importance = runCatching {
                ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
            }.getOrDefault(-1)
            // the copy's app, once the engine bound one to this process
            val app = runCatching {
                top.niunaijun.blackbox.app.BActivityThread.getAppProcessName()?.let { p -> "$p@" + top.niunaijun.blackbox.app.BActivityThread.getUserId() }
            }.getOrNull()
            val who = if (app.isNullOrEmpty()) label else "$label ($app)"
            val note = traffic.takeNote(now, "binder watch: $who pid=${android.os.Process.myPid()} importance=$importance")
            if (note != null) CrashLog.note(note)
        }
    }
}
