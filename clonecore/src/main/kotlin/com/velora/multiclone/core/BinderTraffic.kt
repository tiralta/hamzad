package com.velora.multiclone.core

/**
 * 0.2.36: what a copy process does over binder, for the reports of copies Android ends for
 * "excessive binder traffic during cached" (hamzad-reports #6 Play Store, #13, #56 Google Play
 * services: every version since 0.2.20, no stack in the exit record).
 *
 * Android's freezer cannot freeze a cached process while it has binder transactions in flight
 * (calls it makes that wait, or calls coming in); after repeated failed tries it kills it. The
 * exit record says nothing about which calls. The app side (BinderWatch) feeds every outgoing
 * binder call of a copy process here: a count per minute, a sampled stack key when the minute is
 * busy, and every call slower than [slowMs]. [takeNote] gives at most one line for Hamzad's local
 * log every [noteGapMs] — the log goes with the next report of that copy.
 *
 * Thread-safe; cheap on the per-call path (one synchronized counter bump, a sample every
 * [sampleEvery] calls once a minute passed [sampleAfter]).
 */
class BinderTraffic(
    val windowMs: Long = 60_000,
    val stormCalls: Int = 3_000,
    val sampleAfter: Int = 600,
    val sampleEvery: Int = 20,
    val slowMs: Long = 3_000,
    val noteGapMs: Long = 10 * 60_000,
    val maxKeys: Int = 40,
) {
    private var windowStart = -1L
    private var count = 0
    private val samples = HashMap<String, Int>()
    private var stormNote: String? = null
    private var stormMax = 0
    private val slow = LinkedHashMap<String, LongArray>() // key -> [count, max ms]
    private var lastNote = Long.MIN_VALUE / 2

    /** One outgoing call started at [now]; true when the caller should take a stack sample. */
    @Synchronized
    fun onCall(now: Long): Boolean {
        if (windowStart < 0) windowStart = now
        if (now - windowStart >= windowMs) roll(now)
        count++
        return count > sampleAfter && count % sampleEvery == 0
    }

    @Synchronized
    fun onSample(key: String) {
        if (key.isEmpty()) return
        if (samples.size < maxKeys || key in samples) samples[key] = (samples[key] ?: 0) + 1
    }

    /** A call that took [ms] (only reported when >= [slowMs]). */
    @Synchronized
    fun onSlow(key: String, ms: Long) {
        if (ms < slowMs) return
        val k = key.ifEmpty { "?" }
        val e = slow[k]
        if (e == null) {
            if (slow.size < maxKeys) slow[k] = longArrayOf(1, ms)
        } else {
            e[0]++
            if (ms > e[1]) e[1] = ms
        }
    }

    private fun roll(now: Long) {
        val secs = ((now - windowStart) / 1000).coerceAtLeast(1)
        if (count >= stormCalls && count > stormMax) {
            stormMax = count
            stormNote = "binder storm: $count calls in ${secs}s" + topText(samples, "calls sampled")
        }
        windowStart = now
        count = 0
        samples.clear()
    }

    /** The note to write now, or null (nothing new, or the last one was under [noteGapMs] ago). */
    @Synchronized
    fun takeNote(now: Long, context: String = ""): String? {
        if (windowStart >= 0 && now - windowStart >= windowMs) roll(now)
        if (stormNote == null && slow.isEmpty()) return null
        if (now - lastNote < noteGapMs) return null
        lastNote = now
        val parts = ArrayList<String>()
        stormNote?.let { parts += it }
        if (slow.isNotEmpty()) {
            parts += "slow binder calls (>= ${slowMs / 1000}s): " + slow.entries.sortedByDescending { it.value[1] }.take(8)
                .joinToString("; ") { "${it.key} ×${it.value[0]} max ${it.value[1]}ms" }
        }
        stormNote = null
        stormMax = 0
        slow.clear()
        return (if (context.isNotEmpty()) "$context\n" else "") + parts.joinToString("\n")
    }

    private fun topText(m: Map<String, Int>, what: String): String {
        if (m.isEmpty()) return ""
        val total = m.values.sum()
        return "; top ($total $what): " + m.entries.sortedByDescending { it.value }.take(6).joinToString("; ") { "${it.key} ×${it.value}" }
    }

    companion object {
        private val SKIP_PREFIX = listOf("java.lang.reflect.", "java.lang.Thread", "dalvik.system.VMStack", "com.velora.multiclone.BinderWatch",
            "\$Proxy", "jdk.internal.", "sun.", "android.os.BinderProxy", "android.os.Binder\$",
            "top.niunaijun.blackbox.fake.hook.ClassInvocationStub", "top.niunaijun.blackbox.utils.SafeReturn")

        /**
         * A short key from a stack (frames as "class.method", innermost first): the first frame
         * after BinderProxy.transact (the AIDL proxy method = the service and call), then the
         * first two frames outside framework binder plumbing (who called it).
         */
        fun keyOf(frames: List<String>): String {
            val start = frames.indexOfLast { it.startsWith("android.os.BinderProxy.") }
            val rest = (if (start >= 0) frames.drop(start + 1) else frames).filter { f -> SKIP_PREFIX.none { f.startsWith(it) } }
            if (rest.isEmpty()) return ""
            val call = shortCall(rest[0])
            val after = rest.drop(1).filter { !it.contains("\$Stub\$Proxy.") && !it.contains("\$\$Nest\$") }
            // the framework API it went through (first framework frame), then who called that:
            // the first two frames outside the framework (the copy's app or the engine)
            val api = after.firstOrNull()?.takeIf { isFramework(it) }
            val callers = after.filter { !isFramework(it) }.take(2)
            return (listOf(call) + (listOfNotNull(api) + callers).map(::shortCall)).joinToString(" < ")
        }

        private val FRAMEWORK = listOf("android.", "com.android.internal.", "java.", "javax.", "kotlin.", "kotlinx.", "dalvik.", "libcore.", "sun.", "jdk.")

        fun isFramework(frame: String) = FRAMEWORK.any { frame.startsWith(it) }

        /** "android.content.pm.IPackageManager$Stub$Proxy.getPackageInfo" -> "IPackageManager.getPackageInfo". */
        fun shortCall(frame: String): String {
            val method = frame.substringAfterLast('.')
            val cls = frame.substringBeforeLast('.', "").substringAfterLast('.').replace("\$Stub\$Proxy", "").replace("\$Proxy", "")
            return if (cls.isEmpty()) method else "$cls.$method"
        }
    }
}
