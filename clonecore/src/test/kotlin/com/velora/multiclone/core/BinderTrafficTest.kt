package com.velora.multiclone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BinderTrafficTest {
    @Test fun keyFromStack() {
        val frames = listOf(
            "dalvik.system.VMStack.getThreadStackTrace",
            "java.lang.Thread.getStackTrace",
            "com.velora.multiclone.BinderWatch.handle",
            "java.lang.reflect.Proxy.invoke",
            "\$Proxy7.onTransactStarted",
            "android.os.BinderProxy.transact",
            "android.content.pm.IPackageManager\$Stub\$Proxy.getPackageInfo",
            "java.lang.reflect.Method.invoke",
            "top.niunaijun.blackbox.fake.hook.ClassInvocationStub.invoke",
            "\$Proxy3.getPackageInfo",
            "android.app.ApplicationPackageManager.getPackageInfoAsUser",
            "com.google.android.finsky.Foo.bar",
            "java.lang.Thread.run",
        )
        assertEquals("IPackageManager.getPackageInfo < ApplicationPackageManager.getPackageInfoAsUser < Foo.bar", BinderTraffic.keyOf(frames))
        // the engine's own call through the PackageManager cache (run 52703004638 :black storm)
        val engine = listOf(
            "android.os.BinderProxy.transact",
            "android.content.pm.IPackageManager\$Stub\$Proxy.getApplicationInfo",
            "android.content.pm.PackageManager.getApplicationInfoAsUserUncached",
            "android.content.pm.PackageManager.-\$\$Nest\$smgetApplicationInfoAsUserUncached",
            "android.content.pm.PackageManager\$2.recompute",
            "android.app.PropertyInvalidatedCache.query",
            "android.app.ApplicationPackageManager.getApplicationInfoAsUser",
            "top.niunaijun.blackbox.core.system.pm.PackageManagerCompat.hostSharedLibraryInfo",
            "top.niunaijun.blackbox.core.system.pm.PackageManagerCompat.fixJar",
            "top.niunaijun.blackbox.core.system.pm.PackageManagerCompat.generateApplicationInfo",
        )
        assertEquals("IPackageManager.getApplicationInfo < PackageManager.getApplicationInfoAsUserUncached < PackageManagerCompat.hostSharedLibraryInfo < PackageManagerCompat.fixJar",
            BinderTraffic.keyOf(engine))
        assertEquals("", BinderTraffic.keyOf(emptyList()))
        assertEquals("IBActivityManagerService.startService", BinderTraffic.shortCall("top.niunaijun.blackbox.core.system.am.IBActivityManagerService\$Stub\$Proxy.startService"))
    }

    @Test fun quietProcessWritesNothing() {
        val t = BinderTraffic()
        var now = 0L
        repeat(100) { assertFalse(t.onCall(now)); now += 100 }
        assertNull(t.takeNote(now + 120_000))
    }

    @Test fun stormIsNotedOncePerGap() {
        val t = BinderTraffic(stormCalls = 1000, sampleAfter = 100, sampleEvery = 10)
        var now = 1_000L
        var sampled = 0
        repeat(5000) {
            if (t.onCall(now)) { sampled++; t.onSample(if (sampled % 3 == 0) "IGms.b < X.y" else "IContentProvider.query < Finsky.q") }
            now += 10 // 50 s of calls
        }
        assertTrue(sampled > 0)
        // the minute ends
        val note = t.takeNote(now + 20_000, "copy com.android.vending@1 importance=400")
        assertTrue(note, note!!.startsWith("copy com.android.vending@1 importance=400\nbinder storm: 5000 calls in"))
        assertTrue(note, note.contains("IContentProvider.query < Finsky.q ×"))
        // next minute: another storm, but within the gap -> nothing now
        repeat(5000) { t.onCall(now + 30_000 + it * 10L) }
        assertNull(t.takeNote(now + 100_000))
        // after the gap it is written
        val later = t.takeNote(now + 20_000 + 10 * 60_000 + 1)
        assertTrue(later, later!!.startsWith("binder storm: 5000 calls"))
    }

    @Test fun slowCalls() {
        val t = BinderTraffic(slowMs = 3_000)
        t.onCall(0)
        t.onSlow("IBActivityManagerService.bindService < A.b", 2_999)
        assertNull(t.takeNote(1_000))
        t.onSlow("IBActivityManagerService.bindService < A.b", 20_000)
        t.onSlow("IBActivityManagerService.bindService < A.b", 5_000)
        t.onSlow("IContentProvider.call < C.d", 4_000)
        val n = t.takeNote(2_000)!!
        assertEquals("slow binder calls (>= 3s): IBActivityManagerService.bindService < A.b ×2 max 20000ms; IContentProvider.call < C.d ×1 max 4000ms", n)
        assertNull(t.takeNote(3_000))
    }
}
