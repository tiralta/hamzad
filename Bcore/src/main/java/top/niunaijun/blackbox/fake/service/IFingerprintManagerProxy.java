package top.niunaijun.blackbox.fake.service;

/**
 * Fingerprint service (Android 6+). 0.2.24: getWho used the GraphicsStats stub on the fingerprint
 * binder (wrong interface), and only a few methods named the host package. Now the real
 * IFingerprintService stub is used and every call that names the copy's own package reports the
 * host's (same rule as the other own-package services).
 */
public class IFingerprintManagerProxy extends OwnPackageServiceProxy {
    public IFingerprintManagerProxy() {
        super("fingerprint", "android.hardware.fingerprint.IFingerprintService$Stub");
    }
}
