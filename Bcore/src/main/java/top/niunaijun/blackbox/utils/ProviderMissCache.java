package top.niunaijun.blackbox.utils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 0.2.22: short negative cache for providers of copies that failed to come up.
 *
 * Inside a copy, a provider of another installed copy (e.g. GSF's com.google.android.gsf.gservices)
 * is looked up through the engine: resolve, start/find its process, and ask that process for the
 * binder, which installs the provider there on demand. When the install fails every time (API 33/34:
 * GservicesProvider.onCreate throws SecurityException READ_DEVICE_CONFIG, the host does not hold
 * it), every lookup repeated the whole round trip plus a new failing install, ~30 ms each. Play
 * Store 35.6 does ~460 Gservices lookups per process start, partly on its main thread inside
 * Application.onCreate: bindApplication took 15-19 s instead of 0.3-2 s, and the ProxyService bind
 * ANRed on GMS smoke API 34 (runs 51930697642 attempt 1 and 51987936849).
 *
 * After a miss the same authority answers "not found" at once for [ttlMs], which is what each of
 * those lookups returned anyway; afterwards the next lookup tries the engine again. Pure,
 * JVM-tested; per process.
 */
public final class ProviderMissCache {
    public static final long DEFAULT_TTL_MS = 2_000L;
    static final int MAX_ENTRIES = 256;

    private final long ttlMs;
    private final Map<String, Long> until = new ConcurrentHashMap<>();

    public ProviderMissCache(long ttlMs) {
        this.ttlMs = ttlMs;
    }

    private static String key(String authority, int userId) {
        return userId + "/" + authority;
    }

    /** Remembers that [authority] for [userId] had no binder at [nowMs]. */
    public void recordMiss(String authority, int userId, long nowMs) {
        if (authority == null || ttlMs <= 0) return;
        if (until.size() >= MAX_ENTRIES) until.clear();
        until.put(key(authority, userId), nowMs + ttlMs);
    }

    /** True while a recorded miss of [authority] for [userId] is younger than the ttl. */
    public boolean isMiss(String authority, int userId, long nowMs) {
        if (authority == null) return false;
        String k = key(authority, userId);
        Long u = until.get(k);
        if (u == null) return false;
        if (nowMs < u) return true;
        until.remove(k, u);
        return false;
    }
}
