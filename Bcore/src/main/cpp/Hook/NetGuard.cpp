// 0.2.28 «فقط با VPN»: in a copy's process, refuse internet connect/send while no VPN is up.
#include <jni.h>
#include <errno.h>
#include <string.h>
#include <atomic>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/types.h>
#include "Dobby/dobby.h"
#include "xdl.h"
#include <android/log.h>
#define NG_TAG "NetGuard"
#define LOGD(...) __android_log_print(ANDROID_LOG_INFO, NG_TAG, __VA_ARGS__)

static std::atomic<bool> g_enabled(false);
static std::atomic<bool> g_vpnUp(true);
static std::atomic<bool> g_installed(false);
static thread_local bool t_bypass = false;   // the exit-IP check thread only

static int (*orig_connect)(int, const struct sockaddr *, socklen_t) = nullptr;
static ssize_t (*orig_sendto)(int, const void *, size_t, int, const struct sockaddr *, socklen_t) = nullptr;
static ssize_t (*orig_sendmsg)(int, const struct msghdr *, int) = nullptr;

static bool isLoopback(const struct sockaddr *addr) {
    if (addr->sa_family == AF_INET) {
        const struct sockaddr_in *a = (const struct sockaddr_in *) addr;
        return (ntohl(a->sin_addr.s_addr) >> 24) == 127;
    }
    if (addr->sa_family == AF_INET6) {
        const struct sockaddr_in6 *a = (const struct sockaddr_in6 *) addr;
        if (IN6_IS_ADDR_LOOPBACK(&a->sin6_addr)) return true;
        if (IN6_IS_ADDR_V4MAPPED(&a->sin6_addr)) return a->sin6_addr.s6_addr[12] == 127;
        return false;
    }
    return true;  // AF_UNIX and the rest stay allowed
}

static bool blocked(const struct sockaddr *addr, socklen_t len) {
    if (t_bypass || !g_enabled.load() || g_vpnUp.load() || addr == nullptr || len < sizeof(sa_family_t)) return false;
    if (addr->sa_family != AF_INET && addr->sa_family != AF_INET6) return false;
    return !isLoopback(addr);
}

static int my_connect(int fd, const struct sockaddr *addr, socklen_t len) {
    if (blocked(addr, len)) { errno = ENETUNREACH; return -1; }
    return orig_connect(fd, addr, len);
}

static ssize_t my_sendto(int fd, const void *buf, size_t n, int flags, const struct sockaddr *addr, socklen_t len) {
    if (blocked(addr, len)) { errno = ENETUNREACH; return -1; }
    return orig_sendto(fd, buf, n, flags, addr, len);
}

static ssize_t my_sendmsg(int fd, const struct msghdr *msg, int flags) {
    if (msg != nullptr && blocked((const struct sockaddr *) msg->msg_name, msg->msg_namelen)) {
        errno = ENETUNREACH; return -1;
    }
    return orig_sendmsg(fd, msg, flags);
}

static void install() {
    bool expected = false;
    if (!g_installed.compare_exchange_strong(expected, true)) return;
    void *h = xdl_open("libc.so", XDL_DEFAULT);
    if (!h) { LOGD("NetGuard: libc not found"); return; }
    void *c = xdl_sym(h, "connect", nullptr);
    void *s = xdl_sym(h, "sendto", nullptr);
    void *m = xdl_sym(h, "sendmsg", nullptr);
    if (c) DobbyHook(c, (void *) my_connect, (void **) &orig_connect);
    if (s) DobbyHook(s, (void *) my_sendto, (void **) &orig_sendto);
    if (m) DobbyHook(m, (void *) my_sendmsg, (void **) &orig_sendmsg);
    xdl_close(h);
    LOGD("NetGuard installed c=%d s=%d m=%d", orig_connect != nullptr, orig_sendto != nullptr, orig_sendmsg != nullptr);
}

void setNetGuard(JNIEnv *env, jclass clazz, jboolean enabled, jboolean vpnUp) {
    g_vpnUp.store(vpnUp == JNI_TRUE);
    if (enabled == JNI_TRUE) install();
    // Only block once every hook is in place, so a half-installed guard never leaks or breaks.
    g_enabled.store(enabled == JNI_TRUE && orig_connect != nullptr && orig_sendto != nullptr && orig_sendmsg != nullptr);
}

void setNetGuardBypass(JNIEnv *env, jclass clazz, jboolean on) {
    t_bypass = on == JNI_TRUE;
}
