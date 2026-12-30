



#ifndef BLACKBOX_BINDERHOOK_H
#define BLACKBOX_BINDERHOOK_H


#include "BaseHook.h"

class BinderHook : public BaseHook{
public:
    static void init(JNIEnv *env);
    // 0.2.40: state the getCallingUid hook answers from (no JNI inside the hook)
    static void setUidState(int active, int hostUid, int ownAppId, int callingBUid, int webView);
    static void putPidAppId(int pid, int appId, int ttlMs);
    static void putPackageAppId(const char *pkg, int appId);
    static int takeMisses(int *out, int max, int timeoutMs);
    static int attachSharedTable(int fd, int ownAppId);
    static int cmdlinePackage(int pid, char *out, int max);
    static int resolveForTest(int orig, int callingPid);
};

#endif 
