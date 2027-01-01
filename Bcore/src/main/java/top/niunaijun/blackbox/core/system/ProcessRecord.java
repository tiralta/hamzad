package top.niunaijun.blackbox.core.system;

import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.ConditionVariable;
import android.os.IInterface;
import android.os.Process;

import java.util.Arrays;

import top.niunaijun.blackbox.core.IBActivityThread;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.proxy.ProxyManifest;

public class ProcessRecord extends Binder {
    public final ApplicationInfo info;
    final public String processName;
    public volatile IBActivityThread bActivityThread;
    public IInterface appThread;
    public int uid;
    public volatile int pid;
    public int buid;
    public int bpid;
    public int callingBUid;
    public int userId;

    public ConditionVariable initLock = new ConditionVariable();
    /**
     * 0.2.22: true from the reservation under mProcessLock until the start is committed or rolled
     * back (BProcessManagerService.startProcessLocked). bActivityThread and initLock are set during
     * the attach, BEFORE the commit, so they cannot tell a finished start from a running one.
     */
    public volatile boolean starting;
    /** opened once the start is committed or rolled back; other starts of the same copy wait on it */
    public final ConditionVariable startDone = new ConditionVariable();

    public ProcessRecord(ApplicationInfo info, String processName) {
        this.info = info;
        this.processName = processName;
    }

    public int getCallingBUid() {
        return callingBUid;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(new Object[]{processName, pid, buid, bpid, uid, pid, userId});
    }

    public String getProviderAuthority() {
        return ProxyManifest.getProxyAuthorities(bpid);
    }

    public AppConfig getClientConfig() {
        AppConfig config = new AppConfig();
        config.packageName = info.packageName;
        config.processName = processName;
        config.bpid = bpid;
        config.buid = buid;
        config.uid = uid;
        config.callingBUid = callingBUid;
        config.userId = userId;
        config.token = this;
        return config;
    }

    public void kill() {
        // 0.2.49 (audit; adapted from upstream NewBlackBox PR #75 by rsanjuan87, Apache-2.0): a record
        // whose pid was never resolved (start failed half-way, pid = -1) used to kill nothing, so
        // the stub process lived on as a half-started copy. Look the pid up by the stub's name, but
        // not for a record whose client is already dead (onProcessDie): the same stub slot may be
        // running a newer process by then, which must not be killed.
        int target = pid;
        boolean clientDead = false;
        try {
            clientDead = bActivityThread != null && !bActivityThread.asBinder().isBinderAlive();
        } catch (Throwable ignored) {
            clientDead = true;
        }
        if (target <= 0 && !clientDead) {
            try {
                target = BProcessManagerService.getPid(top.niunaijun.blackbox.BlackBoxCore.getContext(),
                        top.niunaijun.blackbox.proxy.ProxyManifest.getProcessName(bpid));
            } catch (Throwable ignored) {
                target = -1;
            }
        }
        if (target > 0 && target != Process.myPid()) {
            try {
                Process.killProcess(target);
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }
    }

    public String getPackageName() {
        return info.packageName;
    }
}
