package top.niunaijun.blackbox.fake.service;

/**
 * 0.2.24 (owner's phone, Atomic Mail copy, fingerprint lock): BiometricManager.canAuthenticate and
 * BiometricPrompt.authenticate go to the "auth" service (IAuthService, Android 10+) with
 * opPackageName = the copy's own package. The system checks that String against the calling uid
 * (the host's), so the prompt failed in the copy and the app lost its biometric-locked login.
 * The copy's own package is reported as the host's; no other argument is touched.
 */
public class IAuthServiceProxy extends OwnPackageServiceProxy {
    public IAuthServiceProxy() {
        super("auth", "android.hardware.biometrics.IAuthService$Stub");
    }
}
