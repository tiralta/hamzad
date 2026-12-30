package com.velora.multiclone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TombstoneTest {
    // ---- a tiny protobuf writer, enough for tombstone.proto
    private class W {
        val out = ByteArrayOutputStream()
        fun varint(v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7fL.inv()) == 0L) { out.write(x.toInt()); return }
                out.write(((x and 0x7f) or 0x80).toInt())
                x = x ushr 7
            }
        }
        fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun int(field: Int, v: Long) { tag(field, 0); varint(v) }
        fun bytes(field: Int, b: ByteArray) { tag(field, 2); varint(b.size.toLong()); out.write(b) }
        fun str(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))
        fun msg(field: Int, build: W.() -> Unit) = bytes(field, W().apply(build).out.toByteArray())
        fun fixed64(field: Int) { tag(field, 1); repeat(8) { out.write(0) } }
    }

    private fun frame(w: W, rel: Long, fn: String, off: Long, file: String) = w.msg(4) {
        int(1, rel); int(2, rel + 0x7000000000L); int(3, 0x7fff0000L)
        if (fn.isNotEmpty()) str(4, fn)
        int(5, off); str(6, file); str(8, "0123456789abcdef0123456789abcdef01234567")
    }

    private fun sample(): ByteArray = W().apply {
        int(1, 1) // arm64
        str(2, "samsung/a26/a26:17/xyz:user/release-keys")
        int(5, 4242); int(6, 4250); int(7, 10490)
        str(9, "com.velora.multiclone:p1")
        int(20, 37)
        msg(10) { int(1, 11); str(2, "SIGSEGV"); int(3, 1); str(4, "SEGV_MAPERR"); int(8, 1); int(9, 0x10) }
        str(14, "")
        msg(15) { str(1, "null pointer dereference") }
        // threads: main (other) then the crashing one
        msg(16) {
            int(1, 4242)
            msg(2) {
                int(1, 4242); str(2, "com.android.vending")
                msg(3) { str(1, "x0"); int(2, 5) }
                frame(this, 0x1234, "syscall", 28, "/apex/com.android.runtime/lib64/bionic/libc.so")
                frame(this, 0x5678, "android.os.MessageQueue.nativePollOnce", 0, "/apex/com.android.art/javalib/arm64/boot.oat")
            }
        }
        msg(16) {
            int(1, 4250)
            msg(2) {
                int(1, 4250); str(2, "pfx-worker")
                frame(this, 0xabc, "art::ArtMethod::GetOatMethodQuickCode(art::PointerSize)", 52, "/apex/com.android.art/lib64/libart.so")
                frame(this, 0xdef, "", 0, "/data/app/~~x==/com.android.vending-y==/oat/arm64/base.odex")
            }
        }
        fixed64(99) // an unknown field is skipped
        msg(17) { int(1, 0x1000); int(2, 0x2000); str(7, "/system/lib64/libc.so") }
        msg(18) {
            str(1, "main")
            msg(2) { str(1, "12-30 06:35:04.100"); int(2, 4242); int(3, 4250); int(4, 6); str(5, "Finsky"); str(6, "something went wrong\n") }
            msg(2) { str(1, "12-30 06:35:03.900"); int(2, 4242); int(3, 4242); int(4, 4); str(5, "MCSMOKE"); str(6, "NATIVE_MARK 77") }
        }
    }.out.toByteArray()

    @Test fun parsesSignalThreadsAndLogs() {
        val t = Tombstone.parse(sample())
        assertNotNull(t)
        t!!
        assertEquals(4242, t.pid)
        assertEquals(4250, t.tid)
        assertEquals("SIGSEGV", t.signalName)
        assertEquals(11, t.signalNumber)
        assertEquals("SEGV_MAPERR", t.codeName)
        assertTrue(t.hasFaultAddress)
        assertEquals(0x10L, t.faultAddress)
        assertEquals(listOf("null pointer dereference"), t.causes)
        assertEquals(2, t.threads.size)
        assertEquals("pfx-worker", t.crashing!!.name)
        assertEquals(2, t.crashing!!.frames.size)
        assertEquals(37, t.uptimeSeconds)
        // logs sorted by time
        assertEquals(listOf("NATIVE_MARK 77", "something went wrong"), t.logs.map { it.message })
    }

    @Test fun textAndSignature() {
        val t = Tombstone.parse(sample())!!
        val text = Tombstone.text(t)
        assertTrue(text, text.startsWith("Signal: SIGSEGV (11), code 1 (SEGV_MAPERR), fault addr 0x10\n"))
        assertTrue(text, text.contains("Cause: null pointer dereference"))
        assertTrue(text, text.contains("Crashing thread: tid=4250 \"pfx-worker\"  (2 threads)"))
        assertTrue(text, text.contains("#00 pc 0xabc  /apex/com.android.art/lib64/libart.so (art::ArtMethod::GetOatMethodQuickCode(art::PointerSize)+52)"))
        assertTrue(text, text.contains("#01 pc 0xdef  /data/app/~~x==/com.android.vending-y==/oat/arm64/base.odex"))
        assertTrue(text, text.contains("\"com.android.vending\" tid=4242  boot.oat!android.os.MessageQueue.nativePollOnce"))
        assertTrue(text, text.contains("12-30 06:35:04.100 4250 E Finsky: something went wrong"))
        assertTrue(text, text.contains("I MCSMOKE: NATIVE_MARK 77"))
        // nothing the redaction would hide in the frame lines (rel pc short hex)
        assertEquals(text, text.lines().filter { it.contains("#00") }.joinToString(""), CrashReports.redact(text.lines().filter { it.contains("#00") }.joinToString("")))
        val sig = Tombstone.signatureLines(t)
        assertEquals("SIGSEGV", sig.first())
        assertEquals(listOf("libart.so!art::ArtMethod::GetOatMethodQuickCode", "base.odex"), ProblemReports.nativeFrames(sig))
    }

    @Test fun abortMessageAndSender() {
        val b = W().apply {
            int(5, 10); int(6, 10)
            msg(10) { int(1, 6); str(2, "SIGABRT"); int(3, -6L); str(4, "SI_TKILL"); int(5, 1); int(7, 10) }
            str(14, "JNI DETECTED ERROR IN APPLICATION: use of deleted global reference")
            msg(16) { int(1, 10); msg(2) { int(1, 10); str(2, "main"); frame(this, 0x99, "abort", 164, "/apex/com.android.runtime/lib64/bionic/libc.so") } }
        }.out.toByteArray()
        val t = Tombstone.parse(b)!!
        val text = Tombstone.text(t)
        assertTrue(text, text.contains("Abort message: JNI DETECTED ERROR IN APPLICATION: use of deleted global reference"))
        assertTrue(text, text.contains("sent by pid 10"))
        assertEquals(listOf("libc.so!abort"), ProblemReports.nativeFrames(Tombstone.signatureLines(t)))
    }

    @Test fun cutTombstoneKeepsWhatWasRead() {
        val full = sample()
        // cut inside the log buffers (the end): signal and threads are still there
        val cut = full.copyOf(full.size - 10)
        val t = Tombstone.parse(cut)
        assertNotNull(t)
        assertEquals("SIGSEGV", t!!.signalName)
        assertEquals(2, t.threads.size)
    }

    @Test fun readableTextFallback() {
        assertEquals("Cmd line: a\nsignal 6", NativeCrash.readableText("Cmd line: a\nsignal 6\n".toByteArray()))
        assertNull(NativeCrash.readableText(ByteArray(64) { it.toByte() }))
        assertNull(NativeCrash.readableText(null))
    }

    @Test fun notATombstone() {
        assertNull(Tombstone.parse(null))
        assertNull(Tombstone.parse(ByteArray(0)))
        assertNull(Tombstone.parse("*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***\nBuild fingerprint: 'x'\npid: 1, tid: 1, name: main  >>> a <<<\nsignal 11 (SIGSEGV)".toByteArray()))
        assertNull(Tombstone.parse(ByteArray(64) { 0xff.toByte() }))
    }
}
