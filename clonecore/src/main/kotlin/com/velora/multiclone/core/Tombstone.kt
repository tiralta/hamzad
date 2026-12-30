package com.velora.multiclone.core

/**
 * 0.2.36: the tombstone of a natively crashed process, read as the protobuf it is.
 *
 * Android 12+ hands the app the tombstone of its own natively crashed process through
 * ApplicationExitInfo.getTraceInputStream as a `Tombstone` protobuf (AOSP
 * system/core/debuggerd/proto/tombstone.proto). Up to 0.2.35 the report kept only printable
 * strings of it ([NativeCrash.digest]): every thread's frames mixed together, no fault address,
 * no abort message, and not which thread crashed. The phone reports of Play Store / Hark copies
 * (hamzad-reports #17, #38, #59, #60, #61) could not be read for that reason. This reads the
 * fields that say where and why: signal (+ code, fault address, sender), abort message, causes,
 * the crashing thread's backtrace (function + offset, library, rel pc), and the end of the
 * process's own log that debuggerd puts in the tombstone.
 *
 * Tolerant: a cut or damaged tombstone gives what was read before the damage; non-protobuf input
 * (Android 11 text tombstones, anything else) gives null.
 */
object Tombstone {
    data class Frame(val relPc: Long, val function: String, val functionOffset: Long, val file: String)
    data class Thread(val id: Int, val name: String, val frames: List<Frame>)
    data class Log(val timestamp: String, val pid: Int, val tid: Int, val priority: Int, val tag: String, val message: String)
    data class Info(
        val pid: Int,
        val tid: Int,
        val signalNumber: Int,
        val signalName: String,
        val code: Int,
        val codeName: String,
        val hasFaultAddress: Boolean,
        val faultAddress: Long,
        val senderPid: Int,
        val hasSender: Boolean,
        val abortMessage: String,
        val causes: List<String>,
        val commandLine: List<String>,
        val threads: Map<Int, Thread>,
        val logs: List<Log>,
        val uptimeSeconds: Int,
    ) {
        val crashing: Thread? get() = threads[tid] ?: threads.values.firstOrNull()
    }

    /** Thrown inside the reader on damaged input; never leaves [parse]. */
    private class Bad : RuntimeException()

    private class Reader(val b: ByteArray, var pos: Int, val end: Int) {
        fun more() = pos < end
        fun varint(): Long {
            var shift = 0
            var out = 0L
            while (true) {
                if (pos >= end || shift > 63) throw Bad()
                val c = b[pos++].toInt() and 0xff
                out = out or ((c and 0x7f).toLong() shl shift)
                if ((c and 0x80) == 0) return out
                shift += 7
            }
        }
        /** Bounds of a length-delimited field's payload; [pos] moves past it. */
        fun lenRange(): IntRange {
            val n = varint()
            if (n < 0 || n > end - pos) throw Bad()
            val s = pos
            pos += n.toInt()
            return s until pos
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> { if (end - pos < 8) throw Bad(); pos += 8 }
                2 -> lenRange()
                5 -> { if (end - pos < 4) throw Bad(); pos += 4 }
                else -> throw Bad()
            }
        }
        fun sub(r: IntRange) = Reader(b, r.first, r.last + 1)
        fun str(r: IntRange) = String(b, r.first, r.last + 1 - r.first, Charsets.UTF_8)
    }

    /** Fields of one message: calls [f] with (field number, wire type, reader positioned at the value). */
    private inline fun Reader.fields(f: (Int, Int) -> Unit) {
        while (more()) {
            val key = varint()
            val field = (key ushr 3).toInt()
            val wire = (key and 7).toInt()
            if (field == 0) throw Bad()
            val before = pos
            f(field, wire)
            if (pos == before) skip(wire)
        }
    }

    const val MAX_FRAMES = 64
    const val MAX_LOGS = 500

    fun parse(bytes: ByteArray?): Info? {
        if (bytes == null || bytes.size < 4) return null
        var pid = 0; var tid = 0; var uptime = 0
        var sigNo = 0; var sigName = ""; var code = 0; var codeName = ""
        var hasFault = false; var fault = 0L; var hasSender = false; var senderPid = 0
        var abort = ""
        val causes = ArrayList<String>()
        val cmd = ArrayList<String>()
        val threads = LinkedHashMap<Int, Thread>()
        val logs = ArrayList<Log>()
        var sawKnown = false
        val r = Reader(bytes, 0, bytes.size)
        try {
            r.fields { field, wire ->
                when {
                    field == 5 && wire == 0 -> { pid = r.varint().toInt(); sawKnown = true }
                    field == 6 && wire == 0 -> { tid = r.varint().toInt(); sawKnown = true }
                    field == 20 && wire == 0 -> uptime = r.varint().toInt()
                    field == 9 && wire == 2 -> cmd += r.str(r.lenRange()).take(200)
                    field == 14 && wire == 2 -> abort = r.str(r.lenRange()).take(2000)
                    field == 10 && wire == 2 -> {
                        sawKnown = true
                        val s = r.sub(r.lenRange())
                        s.fields { f2, w2 ->
                            when {
                                f2 == 1 && w2 == 0 -> sigNo = s.varint().toInt()
                                f2 == 2 && w2 == 2 -> sigName = s.str(s.lenRange())
                                f2 == 3 && w2 == 0 -> code = s.varint().toInt()
                                f2 == 4 && w2 == 2 -> codeName = s.str(s.lenRange())
                                f2 == 5 && w2 == 0 -> hasSender = s.varint() != 0L
                                f2 == 7 && w2 == 0 -> senderPid = s.varint().toInt()
                                f2 == 8 && w2 == 0 -> hasFault = s.varint() != 0L
                                f2 == 9 && w2 == 0 -> fault = s.varint()
                            }
                        }
                    }
                    field == 15 && wire == 2 -> {
                        val c = r.sub(r.lenRange())
                        c.fields { f2, w2 -> if (f2 == 1 && w2 == 2) causes += c.str(c.lenRange()).take(500) }
                    }
                    field == 16 && wire == 2 -> {
                        // map<uint32, Thread> entry: key = 1, value = 2
                        val e = r.sub(r.lenRange())
                        var key = -1
                        var th: Thread? = null
                        e.fields { f2, w2 ->
                            when {
                                f2 == 1 && w2 == 0 -> key = e.varint().toInt()
                                f2 == 2 && w2 == 2 -> th = thread(e.sub(e.lenRange()))
                            }
                        }
                        val got = th
                        if (got != null) threads[if (key >= 0) key else got.id] = got
                    }
                    field == 18 && wire == 2 -> {
                        val lb = r.sub(r.lenRange())
                        lb.fields { f2, w2 ->
                            if (f2 == 2 && w2 == 2) {
                                val m = log(lb.sub(lb.lenRange()))
                                if (m != null) {
                                    logs += m
                                    if (logs.size > MAX_LOGS) logs.removeAt(0)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Bad) {
            // cut / damaged: keep what was read
        } catch (e: RuntimeException) {
        }
        if (!sawKnown || (sigName.isEmpty() && sigNo == 0 && threads.isEmpty())) return null
        return Info(pid, tid, sigNo, sigName, code, codeName, hasFault, fault, senderPid, hasSender, abort,
            causes, cmd, threads, logs.sortedBy { it.timestamp }, uptime)
    }

    private fun thread(t: Reader): Thread {
        var id = 0
        var name = ""
        val frames = ArrayList<Frame>()
        try {
            t.fields { f, w ->
                when {
                    f == 1 && w == 0 -> id = t.varint().toInt()
                    f == 2 && w == 2 -> name = t.str(t.lenRange())
                    f == 4 && w == 2 -> {
                        val fr = t.sub(t.lenRange())
                        if (frames.size < MAX_FRAMES) frames += frame(fr)
                    }
                }
            }
        } catch (e: Bad) {
        }
        return Thread(id, name, frames)
    }

    private fun frame(f: Reader): Frame {
        var rel = 0L; var fn = ""; var off = 0L; var file = ""
        try {
            f.fields { n, w ->
                when {
                    n == 1 && w == 0 -> rel = f.varint()
                    n == 4 && w == 2 -> fn = f.str(f.lenRange())
                    n == 5 && w == 0 -> off = f.varint()
                    n == 6 && w == 2 -> file = f.str(f.lenRange())
                }
            }
        } catch (e: Bad) {
        }
        return Frame(rel, fn, off, file)
    }

    private fun log(m: Reader): Log? {
        var ts = ""; var pid = 0; var tid = 0; var pri = 0; var tag = ""; var msg = ""
        try {
            m.fields { n, w ->
                when {
                    n == 1 && w == 2 -> ts = m.str(m.lenRange())
                    n == 2 && w == 0 -> pid = m.varint().toInt()
                    n == 3 && w == 0 -> tid = m.varint().toInt()
                    n == 4 && w == 0 -> pri = m.varint().toInt()
                    n == 5 && w == 2 -> tag = m.str(m.lenRange())
                    n == 6 && w == 2 -> msg = m.str(m.lenRange())
                }
            }
        } catch (e: Bad) {
            return null
        }
        return Log(ts, pid, tid, pri, tag, msg.trimEnd())
    }

    private fun hex(v: Long) = "0x" + java.lang.Long.toHexString(v)

    /** "/apex/com.android.runtime/lib64/bionic/libc.so (abort+164)" style text of a frame. */
    fun frameText(i: Int, f: Frame): String = buildString {
        append('#').append(i.toString().padStart(2, '0')).append(" pc ").append(hex(f.relPc)).append("  ")
        append(f.file.ifEmpty { "<unknown>" })
        if (f.function.isNotEmpty()) append(" (").append(f.function).append('+').append(f.functionOffset).append(')')
    }

    private val PRI = charArrayOf('?', '?', 'V', 'D', 'I', 'W', 'E', 'F', 'S')

    /**
     * The report text: signal line, abort message, causes, the crashing thread's frames, the
     * other threads' names with their top frame, the last [maxLogs] log lines of the process.
     */
    fun text(t: Info, maxFrames: Int = 40, maxLogs: Int = 30, maxOtherThreads: Int = 25): String = buildString {
        append("Signal: ").append(t.signalName.ifEmpty { "signal ${t.signalNumber}" }).append(" (").append(t.signalNumber).append(')')
        append(", code ").append(t.code).append(t.codeName.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
        if (t.hasFaultAddress) append(", fault addr ").append(hex(t.faultAddress))
        if (t.hasSender) append(", sent by pid ").append(t.senderPid)
        append('\n')
        if (t.uptimeSeconds > 0) append("Process uptime: ").append(t.uptimeSeconds).append(" s\n")
        if (t.commandLine.isNotEmpty()) append("Cmdline: ").append(t.commandLine.joinToString(" ").take(200)).append('\n')
        if (t.abortMessage.isNotBlank()) append("Abort message: ").append(t.abortMessage.trim()).append('\n')
        for (c in t.causes) append("Cause: ").append(c).append('\n')
        val crash = t.crashing
        if (crash != null) {
            append("Crashing thread: tid=").append(crash.id).append(" \"").append(crash.name).append("\"")
                .append("  (").append(t.threads.size).append(" threads)\n")
            crash.frames.take(maxFrames).forEachIndexed { i, f -> append("  ").append(frameText(i, f)).append('\n') }
            if (crash.frames.isEmpty()) append("  (no frames)\n")
        }
        val others = t.threads.values.filter { it !== crash }
        if (others.isNotEmpty()) {
            append("Other threads:\n")
            for (o in others.take(maxOtherThreads)) {
                val top = o.frames.firstOrNull { it.function.isNotEmpty() && !it.file.contains("/libc.so") } ?: o.frames.firstOrNull()
                append("  \"").append(o.name).append("\" tid=").append(o.id)
                if (top != null) append("  ").append(top.file.substringAfterLast('/')).append(top.function.takeIf { it.isNotEmpty() }?.let { "!$it" } ?: "")
                append('\n')
            }
            if (others.size > maxOtherThreads) append("  … ").append(others.size - maxOtherThreads).append(" more\n")
        }
        val tail = t.logs.takeLast(maxLogs)
        if (tail.isNotEmpty()) {
            append("Log of the process (last ").append(tail.size).append("):\n")
            for (l in tail) {
                append("  ").append(l.timestamp).append(' ').append(l.tid).append(' ')
                    .append(PRI.getOrElse(l.priority) { '?' }).append(' ').append(l.tag).append(": ")
                    .append(l.message.replace('\n', ' ').take(220)).append('\n')
            }
        }
    }

    /**
     * Lines for the report signature and title: the crashing thread's frames as
     * "lib.so (function+off)" (what [ProblemReports.nativeFrames] reads), signal first.
     */
    fun signatureLines(t: Info): List<String> {
        val out = ArrayList<String>()
        out += t.signalName.ifEmpty { "signal ${t.signalNumber}" }
        t.crashing?.frames?.forEach { f ->
            val file = f.file.substringAfterLast('/')
            if (file.isNotEmpty()) out += if (f.function.isNotEmpty()) "$file (${f.function}+${f.functionOffset})" else file
        }
        return out
    }
}
