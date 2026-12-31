



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include "Utils/HexDump.h"
#include "Utils/VirtualSpoof.h"
#include "Utils/LinkerReservationHook.h"
#include "hidden_api.h"

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(env->FindClass(VMCORE_CLASS));
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    if (target_path == nullptr || relocate_path == nullptr) {
        return;
    }
    const char *target = env->GetStringUTFChars(target_path, nullptr);
    if (target == nullptr) {
        return;
    }
    const char *relocate = env->GetStringUTFChars(relocate_path, nullptr);
    if (relocate == nullptr) {
        env->ReleaseStringUTFChars(target_path, target);
        return;
    }
    IO::addRule(target, relocate);
    env->ReleaseStringUTFChars(target_path, target);
    env->ReleaseStringUTFChars(relocate_path, relocate);
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

void enableChromiumLinkerReservationCompatibility(JNIEnv *env, jclass clazz,
                                                  jstring nativeLibraryDirectory) {
    const char *directory = nativeLibraryDirectory == nullptr
            ? nullptr : env->GetStringUTFChars(nativeLibraryDirectory, nullptr);
    installChromiumLinkerReservationHook(directory);
    if (directory != nullptr) {
        env->ReleaseStringUTFChars(nativeLibraryDirectory, directory);
    }
}

void setDeviceSpoof(JNIEnv *env, jclass clazz,
                    jstring manufacturer,
                    jstring brand,
                    jstring model,
                    jstring device,
                    jstring product,
                    jstring fingerprint,
                    jstring serial) {
    const char *c_manufacturer = manufacturer ? env->GetStringUTFChars(manufacturer, JNI_FALSE) : nullptr;
    const char *c_brand = brand ? env->GetStringUTFChars(brand, JNI_FALSE) : nullptr;
    const char *c_model = model ? env->GetStringUTFChars(model, JNI_FALSE) : nullptr;
    const char *c_device = device ? env->GetStringUTFChars(device, JNI_FALSE) : nullptr;
    const char *c_product = product ? env->GetStringUTFChars(product, JNI_FALSE) : nullptr;
    const char *c_fingerprint = fingerprint ? env->GetStringUTFChars(fingerprint, JNI_FALSE) : nullptr;
    const char *c_serial = serial ? env->GetStringUTFChars(serial, JNI_FALSE) : nullptr;

    setDeviceSpoofValues(c_manufacturer, c_brand, c_model, c_device, c_product, c_fingerprint, c_serial);

    if (manufacturer) env->ReleaseStringUTFChars(manufacturer, c_manufacturer);
    if (brand) env->ReleaseStringUTFChars(brand, c_brand);
    if (model) env->ReleaseStringUTFChars(model, c_model);
    if (device) env->ReleaseStringUTFChars(device, c_device);
    if (product) env->ReleaseStringUTFChars(product, c_product);
    if (fingerprint) env->ReleaseStringUTFChars(fingerprint, c_fingerprint);
    if (serial) env->ReleaseStringUTFChars(serial, c_serial);
}

// 0.2.40: Binder.getCallingUid hook state (BinderHook.cpp; the hook itself never calls JNI)
void setUidState(JNIEnv *env, jclass clazz, jint active, jint hostUid, jint ownAppId, jint callingBUid, jint webView) {
    BinderHook::setUidState(active, hostUid, ownAppId, callingBUid, webView);
}

void putPidAppId(JNIEnv *env, jclass clazz, jint pid, jint appId, jint ttlMs) {
    BinderHook::putPidAppId(pid, appId, ttlMs);
}

void putPackageAppId(JNIEnv *env, jclass clazz, jstring pkg, jint appId) {
    if (pkg == nullptr) return;
    const char *p = env->GetStringUTFChars(pkg, nullptr);
    if (p == nullptr) return;
    BinderHook::putPackageAppId(p, appId);
    env->ReleaseStringUTFChars(pkg, p);
}

jboolean attachPidTable(JNIEnv *env, jclass clazz, jint fd, jint ownAppId) {
    return BinderHook::attachSharedTable(fd, ownAppId) ? JNI_TRUE : JNI_FALSE;
}

jintArray awaitUidMisses(JNIEnv *env, jclass clazz, jint timeoutMs) {
    int buf[64];
    int n = BinderHook::takeMisses(buf, 64, timeoutMs);
    jintArray out = env->NewIntArray(n);
    if (out != nullptr && n > 0) env->SetIntArrayRegion(out, 0, n, buf);
    return out;
}

jstring cmdlinePackage(JNIEnv *env, jclass clazz, jint pid) {
    char buf[160];
    int n = BinderHook::cmdlinePackage(pid, buf, sizeof(buf));
    if (n <= 0) return nullptr;
    return env->NewStringUTF(buf);
}

jint resolveCallingUidForTest(JNIEnv *env, jclass clazz, jint orig, jint pid) {
    return BinderHook::resolveForTest(orig, pid);
}


// 0.2.44: Hamzad's embedded app secret for the outer layer of «پشتیبان امن» files (OuterSeal).
// NEVER change or remove a shipped secret: backups sealed with it would no longer open. A new
// secret gets a new id. Kept split (masked, mask stored reversed) only to keep it out of plain
// string dumps; it is not a lock on its own (the backup password is).
static const unsigned char kSeal1A[32] = {0x1e, 0xe4, 0x32, 0x82, 0x9f, 0xd0, 0x28, 0x6c, 0x4f, 0x6e, 0xab, 0xcf, 0xe0, 0xe0, 0x3a, 0xa2, 0x3b, 0xa9, 0xf6, 0x52, 0x9d, 0xab, 0x67, 0x60, 0x7b, 0xc9, 0xd4, 0xeb, 0xff, 0x2c, 0xa3, 0x2c};
static const unsigned char kSeal1B[32] = {0xca, 0x6d, 0xe5, 0x05, 0x4c, 0x32, 0xc4, 0x78, 0xb6, 0x42, 0xef, 0x16, 0xd8, 0xd4, 0xfc, 0x27, 0x92, 0xb9, 0x9a, 0x2c, 0xf4, 0xbf, 0x12, 0x1d, 0x13, 0xff, 0x93, 0x0a, 0xf5, 0xfd, 0x50, 0x17};

jbyteArray backupSealSecret(JNIEnv *env, jclass clazz, jint id) {
    if (id != 1) return nullptr;
    unsigned char out[32];
    for (int i = 0; i < 32; i++) out[i] = kSeal1A[i] ^ kSeal1B[31 - i];
    jbyteArray arr = env->NewByteArray(32);
    if (arr != nullptr) env->SetByteArrayRegion(arr, 0, 32, reinterpret_cast<const jbyte *>(out));
    for (int i = 0; i < 32; i++) ((volatile unsigned char *) out)[i] = 0;
    return arr;
}

void setNetGuard(JNIEnv *env, jclass clazz, jboolean enabled, jboolean vpnUp);
void setNetGuardBypass(JNIEnv *env, jclass clazz, jboolean on);

static JNINativeMethod gMethods[] = {
        {"setUidState", "(IIIII)V",                            (void *) setUidState},
        {"backupSealSecret", "(I)[B",                          (void *) backupSealSecret},
        {"putPidAppId", "(III)V",                              (void *) putPidAppId},
        {"putPackageAppId", "(Ljava/lang/String;I)V",          (void *) putPackageAppId},
        {"attachPidTable", "(II)Z",                            (void *) attachPidTable},
        {"awaitUidMisses", "(I)[I",                            (void *) awaitUidMisses},
        {"cmdlinePackage", "(I)Ljava/lang/String;",            (void *) cmdlinePackage},
        {"resolveCallingUidForTest", "(II)I",                  (void *) resolveCallingUidForTest},
        {"setNetGuard", "(ZZ)V",                               (void *) setNetGuard},
        {"setNetGuardBypass", "(Z)V",                          (void *) setNetGuardBypass},
        {"disableHiddenApi", "()Z",                               (void *) disableHiddenApi},
        {"disableResourceLoading", "()Z",                         (void *) disableResourceLoading},
        {"enableChromiumLinkerReservationCompatibility", "(Ljava/lang/String;)V", (void *) enableChromiumLinkerReservationCompatibility},
        {"hideXposed", "()V",                                     (void *) hideXposed},
        {"addIORule",  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",   "()V",                                     (void *) enableIO},
        {"init",       "(I)V",                                    (void *) init},
        {"setDeviceSpoof", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", (void *) setDeviceSpoof},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}
