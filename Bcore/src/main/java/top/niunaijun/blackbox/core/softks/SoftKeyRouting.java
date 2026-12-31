package top.niunaijun.blackbox.core.softks;

import java.util.List;

/**
 * Where a copy's key goes (pure rules, unit tested).
 *
 * New keys (generateKey / importKey) go to the software keystore only when the copy has
 * full-restore on AND the key is one software can stand in for: AES (128/192/256), HMAC, RSA,
 * EC P-224..P-521, without attestation (needs the phone's hardware) and without user
 * authentication binding (fingerprint / screen lock: only the hardware can check those).
 * Everything else goes to the real keystore under the copy's namespace, as without the option.
 *
 * Lookups always try the software keystore first, whatever the option says now, so turning
 * the option off never makes a copy lose keys it already keeps in software.
 */
public final class SoftKeyRouting {
    private SoftKeyRouting() {}

    public enum Target { SOFTWARE, REAL }

    public static final class Decision {
        public final Target target;
        public final String reason;

        Decision(Target target, String reason) {
            this.target = target;
            this.reason = reason;
        }

        public boolean software() {
            return target == Target.SOFTWARE;
        }

        @Override
        public String toString() {
            return target + " (" + reason + ")";
        }
    }

    private static Decision real(String why) {
        return new Decision(Target.REAL, why);
    }

    public static Decision forNewKey(boolean fullRestoreOn, List<Km.Param> params, boolean attestationKeyGiven) {
        if (!fullRestoreOn) return real("full restore off");
        // Device-unique attestation is for device-owner apps only (a permission a copy never has).
        if (Km.has(params, Km.TAG_DEVICE_UNIQUE_ATTESTATION)) return real("device-unique attestation");
        // 0.2.44 (owner 31 Dec: no app may lose its sign-in on a move): attestation-requested keys and
        // fingerprint / screen-lock bound keys are made in software too. Attestation gets a locally
        // signed chain (software security level, honest: a server that insists on Google's hardware
        // root will not accept it); a user-auth-bound key is usable only while the phone is unlocked
        // (Hamzad checks the lock itself, see IKeystoreServiceProxy). The reason says which.
        String extra = "";
        if (attestationKeyGiven || Km.has(params, Km.TAG_ATTESTATION_CHALLENGE)) extra += "+attestation(local chain)";
        if (Km.has(params, Km.TAG_USER_SECURE_ID) || Km.has(params, Km.TAG_USER_AUTH_TYPE)) extra += "+user-auth(Hamzad lock check)";
        if (Km.has(params, Km.TAG_UNLOCKED_DEVICE_REQUIRED)) extra += "+unlocked-device";
        Decision base = forAlgorithm(params);
        if (!base.software() || extra.isEmpty()) return base;
        return new Decision(Target.SOFTWARE, base.reason + extra);
    }

    /** True when the key may only be used while the phone is unlocked (user-auth / unlocked-device-required). */
    public static boolean needsUnlocked(List<Km.Param> authorizations) {
        return Km.has(authorizations, Km.TAG_USER_SECURE_ID) || Km.has(authorizations, Km.TAG_USER_AUTH_TYPE)
                || Km.has(authorizations, Km.TAG_UNLOCKED_DEVICE_REQUIRED);
    }

    /** A user-auth-bound key without a timeout: every use is authorised (BiometricPrompt CryptoObject). */
    public static boolean authPerUse(List<Km.Param> authorizations) {
        return (Km.has(authorizations, Km.TAG_USER_SECURE_ID) || Km.has(authorizations, Km.TAG_USER_AUTH_TYPE))
                && !Km.has(authorizations, Km.TAG_AUTH_TIMEOUT);
    }

    private static Decision forAlgorithm(List<Km.Param> params) {
        Integer alg = Km.intOf(params, Km.TAG_ALGORITHM);
        if (alg == null) return real("no algorithm");
        Integer size = Km.intOf(params, Km.TAG_KEY_SIZE);
        switch (alg) {
            case Km.ALG_AES:
                if (size != null && size != 128 && size != 192 && size != 256) return real("AES key size " + size);
                return new Decision(Target.SOFTWARE, "AES");
            case Km.ALG_HMAC:
                if (size != null && (size < 64 || size > 512 || size % 8 != 0)) return real("HMAC key size " + size);
                return new Decision(Target.SOFTWARE, "HMAC");
            case Km.ALG_RSA:
                if (size != null && (size < 512 || size > 8192)) return real("RSA key size " + size);
                return new Decision(Target.SOFTWARE, "RSA");
            case Km.ALG_EC: {
                int curve = SoftCrypto.curveOf(params);
                if (SoftCrypto.curveName(curve) == null) return real("EC curve " + curve);
                return new Decision(Target.SOFTWARE, "EC");
            }
            default:
                return real("algorithm " + alg + " not emulated");
        }
    }
}
