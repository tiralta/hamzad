// 0.2.40: Binder.getCallingUid() hook without any call back into Java.
//
// Binder.getCallingUid() is a @CriticalNative method (Android 8+): ART calls its native code with
// no JNIEnv, no jclass and no managed-to-native transition (compiled framework code and nterp call
// the function pointer directly). Until 0.2.39 the replacement called back into Java
// (JNI CallStaticIntMethod -> NativeCore.getCallingUid -> HostIdentity, which even made a binder
// call to the engine). JNI calls are forbidden there: when a garbage collection walked such a
// thread's stack it found a frame it could not identify and the copy died:
//   phone reports #65/#66/#67 (Play Store copy, Android 17): SIGSEGV in
//   art::ArtMethod::GetOatMethodQuickCode / "Check failed: found_virtual" under
//   art::Thread::VisitRoots, with libblackbox.so -> CallStaticIntMethodV -> NativeCore.getCallingUid
//   on the stack. Any copy that makes many binder calls (Play Store, Play services, Chrome, Hark)
//   was exposed; the GC timing made it look random.
//
// Now the whole answer is computed here, from plain memory the Java side fills in beforehand
// (NativeCore.setUidState / putPidAppId / putPackageAppId) and from /proc/<pid>/cmdline. Callers
// the table does not know yet are queued for a Java thread (NativeCore.awaitUidMisses), which asks
// the engine and stores the answer for the next call; until then the old per-process answer
// (callingBUid) is used, exactly as 0.2.39 did when the engine did not know a pid.

#include "BinderHook.h"
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <sys/mman.h>
#include <semaphore.h>
#include <unistd.h>
#include <BoxCore.h>
#include "JniHook/JniHook.h"
#include "Log.h"

namespace {

typedef jint (*IntFn)();

IntFn gOrigUid = nullptr;
IntFn gOrigPid = nullptr;

constexpr int FIRST_APPLICATION_UID = 10000;
constexpr int LAST_APPLICATION_UID = 19999;

std::atomic<int> gActive{0};        // 1 while this process is a copy with a known AppConfig
std::atomic<int> gHostUid{-1};
std::atomic<int> gOwnAppId{-1};
std::atomic<int> gCallingBUid{-1};
std::atomic<int> gWebView{0};
std::atomic<int> gMyPid{0};

// pid -> appId, with an expiry (a pid can be reused by another process later)
constexpr int PID_SLOTS = 1024;
struct PidSlot {
    std::atomic<int> pid{0};
    std::atomic<int> appId{-1};
    std::atomic<long long> expiry{0};
};
PidSlot gPids[PID_SLOTS];

// package (FNV-1a 64 of the name) -> appId; a package's appId is the same in every slot
constexpr int PKG_SLOTS = 512;
struct PkgSlot {
    std::atomic<unsigned long long> hash{0};
    std::atomic<int> appId{-1};
};
PkgSlot gPkgs[PKG_SLOTS];

// pids waiting for the Java resolver thread
constexpr int MISS_SLOTS = 64;
std::atomic<int> gMiss[MISS_SLOTS];
sem_t gMissSem;
std::atomic<int> gSemReady{0};

inline bool isAppUid(int uid) { return uid >= FIRST_APPLICATION_UID && uid <= LAST_APPLICATION_UID; }

inline long long nowMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC_COARSE, &ts);
    return (long long) ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

inline unsigned long long fnv(const char *s, size_t n) {
    unsigned long long h = 1469598103934665603ULL;
    for (size_t i = 0; i < n; i++) { h ^= (unsigned char) s[i]; h *= 1099511628211ULL; }
    return h ? h : 1;
}

// 1 = hit (appId written, may be -1 = known not a copy), 0 = miss
int pidLookup(int pid, int *appId) {
    long long now = nowMs();
    for (int k = 0; k < 8; k++) {
        PidSlot &s = gPids[(unsigned) (pid + k) & (PID_SLOTS - 1)];
        if (s.pid.load(std::memory_order_acquire) != pid) continue;
        int a = s.appId.load(std::memory_order_relaxed);
        long long e = s.expiry.load(std::memory_order_relaxed);
        if (s.pid.load(std::memory_order_acquire) != pid) continue;
        if (e < now) return 0;
        *appId = a;
        return 1;
    }
    return 0;
}

void pidStore(int pid, int appId, long long ttlMs) {
    long long now = nowMs();
    PidSlot *target = nullptr;
    for (int k = 0; k < 8; k++) {
        PidSlot &s = gPids[(unsigned) (pid + k) & (PID_SLOTS - 1)];
        int p = s.pid.load(std::memory_order_acquire);
        if (p == pid) { target = &s; break; }
        if (target == nullptr && (p == 0 || s.expiry.load(std::memory_order_relaxed) < now)) target = &s;
    }
    if (target == nullptr) target = &gPids[(unsigned) pid & (PID_SLOTS - 1)];
    target->pid.store(0, std::memory_order_release);
    target->appId.store(appId, std::memory_order_relaxed);
    target->expiry.store(now + ttlMs, std::memory_order_relaxed);
    target->pid.store(pid, std::memory_order_release);
}

int pkgLookup(unsigned long long h) {
    for (int k = 0; k < 16; k++) {
        PkgSlot &s = gPkgs[(unsigned) (h + k) & (PKG_SLOTS - 1)];
        unsigned long long v = s.hash.load(std::memory_order_acquire);
        if (v == 0) return -1;
        if (v == h) return s.appId.load(std::memory_order_relaxed);
    }
    return -1;
}

void pkgStore(unsigned long long h, int appId) {
    for (int k = 0; k < 16; k++) {
        PkgSlot &s = gPkgs[(unsigned) (h + k) & (PKG_SLOTS - 1)];
        unsigned long long v = s.hash.load(std::memory_order_acquire);
        if (v == h) { s.appId.store(appId, std::memory_order_relaxed); return; }
        if (v == 0) {
            s.appId.store(appId, std::memory_order_relaxed);
            unsigned long long z = 0;
            if (s.hash.compare_exchange_strong(z, h, std::memory_order_acq_rel)) return;
            if (z == h) { s.appId.store(appId, std::memory_order_relaxed); return; }
        }
    }
}

// The package part of /proc/<pid>/cmdline ("com.android.vending:background" -> "com.android.vending")
int cmdlinePackageHash(int pid, unsigned long long *out) {
    char path[32];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[160];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = 0;
    size_t len = strnlen(buf, (size_t) n);
    for (size_t i = 0; i < len; i++) if (buf[i] == ':') { len = i; break; }
    if (len == 0) return 0;
    *out = fnv(buf, len);
    return 1;
}

void queueMiss(int pid) {
    for (int k = 0; k < MISS_SLOTS; k++) if (gMiss[k].load(std::memory_order_relaxed) == pid) return;
    int start = (unsigned) pid % MISS_SLOTS;
    for (int k = 0; k < MISS_SLOTS; k++) {
        int z = 0;
        if (gMiss[(start + k) % MISS_SLOTS].compare_exchange_strong(z, pid)) {
            if (gSemReady.load(std::memory_order_acquire)) sem_post(&gMissSem);
            return;
        }
    }
}

// 0.2.40 (GMS smoke soak, "Calling uid: 10001 doesn't match source uid: 10005"): the first call
// from a copy process this process had not seen yet got the per-process fallback, while 0.2.39
// asked the engine synchronously. Every copy process now writes its own pid -> appId (with its
// start time, so a reused pid is never trusted) into one table shared by all copy processes
// (a file under the engine's proc dir, mapped MAP_SHARED); the hook reads it without any call.
struct SharedEntry {
    int pid;            // 0 free, -1 being written
    int appId;
    long long start;    // /proc/<pid>/stat field 22 (starttime)
};
constexpr int SH_SLOTS = 4096;
constexpr size_t SH_BYTES = sizeof(SharedEntry) * SH_SLOTS;
SharedEntry *gShared = nullptr;

long long procStart(int pid) {
    char path[32];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    char buf[512];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = 0;
    char *p = strrchr(buf, ')');
    if (p == nullptr) return -1;
    // after ") " comes field 3 (state); starttime is field 22
    int field = 2;
    for (char *c = p + 1; *c; c++) {
        if (*c == ' ') {
            field++;
            if (field == 22) return strtoll(c + 1, nullptr, 10);
        }
    }
    return -1;
}

void sharedRegister(int pid, int appId) {
    if (gShared == nullptr || pid <= 0) return;
    long long st = procStart(pid);
    for (int k = 0; k < 64; k++) {
        SharedEntry &e = gShared[(unsigned) (pid + k) & (SH_SLOTS - 1)];
        int cur = __atomic_load_n(&e.pid, __ATOMIC_ACQUIRE);
        if (cur == -1) continue;
        bool take = cur == pid || cur == 0;
        if (!take && cur > 0) {
            long long s = __atomic_load_n(&e.start, __ATOMIC_RELAXED);
            take = procStart(cur) != s;   // that process is gone (or its pid was reused)
        }
        if (!take) continue;
        if (!__atomic_compare_exchange_n(&e.pid, &cur, -1, false, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) continue;
        __atomic_store_n(&e.appId, appId, __ATOMIC_RELAXED);
        __atomic_store_n(&e.start, st, __ATOMIC_RELAXED);
        __atomic_store_n(&e.pid, pid, __ATOMIC_RELEASE);
        return;
    }
}

// 1 = found and still the same process
int sharedLookup(int pid, int *appId) {
    if (gShared == nullptr || pid <= 0) return 0;
    for (int k = 0; k < 64; k++) {
        SharedEntry &e = gShared[(unsigned) (pid + k) & (SH_SLOTS - 1)];
        int cur = __atomic_load_n(&e.pid, __ATOMIC_ACQUIRE);
        if (cur == 0) return 0;
        if (cur != pid) continue;
        int a = __atomic_load_n(&e.appId, __ATOMIC_RELAXED);
        long long s = __atomic_load_n(&e.start, __ATOMIC_RELAXED);
        if (__atomic_load_n(&e.pid, __ATOMIC_ACQUIRE) != pid) return 0;
        if (procStart(pid) != s) return 0;
        *appId = a;
        return 1;
    }
    return 0;
}

inline int fallbackUid(int host) {
    int c = gCallingBUid.load(std::memory_order_relaxed);
    return (c > 0 && c < LAST_APPLICATION_UID) ? c : host;
}

// Same rules as NativeCore.getCallingUid (0.2.39), answered from memory only.
jint resolve(int orig) {
    if (orig > 0 && orig < FIRST_APPLICATION_UID) return orig;
    if (orig > LAST_APPLICATION_UID) return orig;
    int host = gHostUid.load(std::memory_order_relaxed);
    if (orig != host || host < 0) return orig;
    if (!gActive.load(std::memory_order_acquire)) return orig;   // not a copy (host / engine)
    if (gWebView.load(std::memory_order_relaxed)) return (jint) getuid();
    int pid = gOrigPid != nullptr ? gOrigPid() : -1;
    int me = gMyPid.load(std::memory_order_relaxed);
    if (pid > 0 && pid == me) {
        int own = gOwnAppId.load(std::memory_order_relaxed);
        return isAppUid(own) ? own : fallbackUid(host);
    }
    if (pid <= 0) return fallbackUid(host);                       // oneway: no pid from the kernel
    int a = -1;
    if (pidLookup(pid, &a)) return isAppUid(a) ? a : fallbackUid(host);
    if (sharedLookup(pid, &a) && isAppUid(a)) {
        pidStore(pid, a, 60000);
        return a;
    }
    unsigned long long h;
    if (cmdlinePackageHash(pid, &h)) {
        int p = pkgLookup(h);
        if (isAppUid(p)) {
            pidStore(pid, p, 60000);
            return p;
        }
    }
    queueMiss(pid);
    return fallbackUid(host);
}

// Replacement for the @CriticalNative Binder.getCallingUid(): takes no arguments (none are passed
// to a critical native; on API < 26, where it is a normal native, the env/jclass arguments are
// simply not read) and never touches JNI.
jint new_getCallingUid_critical() {
    int orig = gOrigUid != nullptr ? gOrigUid() : (int) getuid();
    return resolve(orig);
}

} // namespace

void BinderHook::init(JNIEnv *env) {
    if (!gSemReady.load()) {
        if (sem_init(&gMissSem, 0, 0) == 0) gSemReady.store(1, std::memory_order_release);
    }
    gMyPid.store(getpid());
    const char *clazz = "android/os/Binder";
    gOrigPid = (IntFn) JniHook::GetNativeFun(env, clazz, "getCallingPid", "()I", true);
    void *orig = nullptr;
    JniHook::HookJniFun(env, clazz, "getCallingUid", "()I", (void *) new_getCallingUid_critical,
                        &orig, true);
    gOrigUid = (IntFn) orig;
    ALOGD("BinderHook: getCallingUid hooked=%d pidFn=%d", orig != nullptr, gOrigPid != nullptr);
}

void BinderHook::setUidState(int active, int hostUid, int ownAppId, int callingBUid, int webView) {
    gHostUid.store(hostUid, std::memory_order_relaxed);
    gOwnAppId.store(ownAppId, std::memory_order_relaxed);
    gCallingBUid.store(callingBUid, std::memory_order_relaxed);
    gWebView.store(webView, std::memory_order_relaxed);
    gMyPid.store(getpid(), std::memory_order_relaxed);
    gActive.store(active, std::memory_order_release);
}

void BinderHook::putPidAppId(int pid, int appId, int ttlMs) {
    if (pid > 0) pidStore(pid, appId, ttlMs);
}

void BinderHook::putPackageAppId(const char *pkg, int appId) {
    if (pkg == nullptr || *pkg == 0) return;
    pkgStore(fnv(pkg, strlen(pkg)), appId);
}

int BinderHook::attachSharedTable(int fd, int ownAppId) {
    if (fd < 0) return 0;
    if (gShared == nullptr) {
        off_t size = lseek(fd, 0, SEEK_END);
        if (size < (off_t) SH_BYTES && ftruncate(fd, (off_t) SH_BYTES) != 0) return 0;
        void *m = mmap(nullptr, SH_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (m == MAP_FAILED) return 0;
        gShared = (SharedEntry *) m;
    }
    if (isAppUid(ownAppId)) sharedRegister(getpid(), ownAppId);
    return 1;
}

int BinderHook::takeMisses(int *out, int max, int timeoutMs) {
    if (!gSemReady.load(std::memory_order_acquire)) {
        usleep(timeoutMs * 1000);
        return 0;
    }
    timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeoutMs / 1000;
    ts.tv_nsec += (long) (timeoutMs % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    sem_timedwait(&gMissSem, &ts);
    int n = 0;
    for (int k = 0; k < MISS_SLOTS && n < max; k++) {
        int p = gMiss[k].exchange(0);
        if (p > 0) out[n++] = p;
    }
    return n;
}

int BinderHook::cmdlinePackage(int pid, char *out, int max) {
    char path[32];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t n = read(fd, out, max - 1);
    close(fd);
    if (n <= 0) return 0;
    out[n] = 0;
    int len = (int) strnlen(out, (size_t) n);
    for (int i = 0; i < len; i++) if (out[i] == ':') { len = i; break; }
    out[len] = 0;
    return len;
}

int BinderHook::resolveForTest(int orig, int callingPid) {
    // debug/self-test helper: the same rules with a given pid (no binder call needed)
    IntFn saved = gOrigPid;
    (void) saved;
    if (orig > 0 && orig < FIRST_APPLICATION_UID) return orig;
    if (orig > LAST_APPLICATION_UID) return orig;
    int host = gHostUid.load();
    if (orig != host || host < 0 || !gActive.load()) return orig;
    if (callingPid == gMyPid.load()) {
        int own = gOwnAppId.load();
        return isAppUid(own) ? own : fallbackUid(host);
    }
    int a = -1;
    if (callingPid > 0 && pidLookup(callingPid, &a)) return isAppUid(a) ? a : fallbackUid(host);
    return fallbackUid(host);
}
