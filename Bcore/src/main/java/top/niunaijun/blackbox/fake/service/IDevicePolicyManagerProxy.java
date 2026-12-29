package top.niunaijun.blackbox.fake.service;

import android.content.ComponentName;
import android.content.Context;

import java.lang.reflect.Method;

import black.android.app.admin.BRIDevicePolicyManagerStub;
import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.MethodParameterUtils;


public class IDevicePolicyManagerProxy extends BinderInvocationStub {
    public IDevicePolicyManagerProxy() {
        super(BRServiceManager.get().getService(Context.DEVICE_POLICY_SERVICE));
    }

    @Override
    protected Object getWho() {
        return BRIDevicePolicyManagerStub.get().asInterface(BRServiceManager.get().getService(Context.DEVICE_POLICY_SERVICE));
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    /**
     * 0.2.34 (owner 2026-12-30, report #55 on 0.2.26): Chrome in a copy died on
     * "SecurityException: Caller with uid 10490 is not com.android.chrome" from
     * IDevicePolicyManager.getAccountTypesWithManagementDisabledAsUser(userId, callerPackage, ...)
     * right when AccountManager answered Chrome's account read (the Google sign-in path).
     * IDevicePolicyManager names its caller with String callerPackageName on many calls and the
     * system checks it against the calling (host) uid, so every copy package leaving a copy
     * becomes the host package (HostIdentity, same rule as IConnectivityManager).
     */
    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        top.niunaijun.blackbox.utils.HostIdentity.sanitizeCallingPackageCall(method, args);
        return super.invoke(proxy, method, args);
    }

    /** No account type is ever management-disabled for a copy; never throws into the app. */
    @ProxyMethod("getAccountTypesWithManagementDisabledAsUser")
    public static class GetAccountTypesWithManagementDisabledAsUser extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            try {
                Object r = method.invoke(who, args);
                return r != null ? r : new String[0];
            } catch (Throwable t) {
                top.niunaijun.blackbox.utils.Slog.w("DevicePolicy", "getAccountTypesWithManagementDisabledAsUser: " + t);
                return new String[0];
            }
        }
    }

    @ProxyMethod("getAccountTypesWithManagementDisabled")
    public static class GetAccountTypesWithManagementDisabled extends GetAccountTypesWithManagementDisabledAsUser {
    }

    @ProxyMethod("getStorageEncryptionStatus")
    public static class GetStorageEncryptionStatus extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            MethodParameterUtils.replaceFirstAppPkg(args);
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getDeviceOwnerComponent")
    public static class GetDeviceOwnerComponent extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return new ComponentName("", "");
        }
    }

    @ProxyMethod("getDeviceOwnerName")
    public static class getDeviceOwnerName extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return "BlackBox";
        }
    }

    @ProxyMethod("getProfileOwnerName")
    public static class getProfileOwnerName extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return "BlackBox";
        }
    }

    @ProxyMethod("isDeviceProvisioned")
    public static class isDeviceProvisioned extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return true;
        }
    }
}
