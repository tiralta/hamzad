package com.velora.mcsmoke;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 0.2.44 restore-proof probe (owner 31 Dec: no app may lose its data or sign-in on a restore, also
 * on another phone). With the marker file "vault-add" (files dir, written by CI) the copy makes, once:
 *  - att : an EC key made WITH an attestation challenge (apps that attest their sign-in key)
 *  - auth: an AES key bound to the screen lock (setUserAuthenticationRequired, 300 s), a token
 *          encrypted with it (needs a lock screen: CI sets a PIN first)
 *  - web : WebView / Chrome-like profile files (app_webview/Default/Cookies, app_chrome/Default/History)
 *  - de  : SharedPreferences in device-protected storage (user_de)
 *  - nb  : a file in no_backup
 *  - media: a file in Android/media/<package>
 * Every start reports " vault=att:<ok|..>,auth:<..>,web:<..>,de:<..>,nb:<..>,media:<..> vaultSum=<sha8>"
 * (vaultSum: digest of every value, so CI compares before/after exactly).
 */
final class VaultProbe {
    private VaultProbe() {}

    static final String ATT = "mcsmoke_att";
    static final String AUTH = "mcsmoke_auth";

    static String run(Context c) {
        File marker = new File(c.getFilesDir(), "vault-add");
        boolean add = marker.exists();
        if (add) marker.delete();
        String tok = "auth-" + UUID.randomUUID();
        StringBuilder sb = new StringBuilder(add ? " vaultAdded=true vault=" : " vault=");
        StringBuilder sum = new StringBuilder();
        sb.append("att:").append(att(c, add, sum));
        sb.append(",auth:").append(auth(c, add, tok, sum));
        sb.append(",web:").append(file(c, add, new File(c.getDataDir(), "app_webview/Default/Cookies"), sum)
                + "+" + file(c, add, new File(c.getDataDir(), "app_chrome/Default/History"), sum));
        sb.append(",de:").append(de(c, add, sum));
        sb.append(",nb:").append(file(c, add, new File(c.getNoBackupFilesDir(), "nb-token.txt"), sum));
        File[] media = c.getExternalMediaDirs();
        sb.append(",media:").append(media != null && media.length > 0 && media[0] != null
                ? file(c, add, new File(media[0], "media-token.txt"), sum) : "nodir");
        sb.append(" vaultSum=").append(sha8(sum.toString()));
        sb.append(" mediaDir=").append(media != null && media.length > 0 && media[0] != null
                ? media[0].getAbsolutePath().replace(' ', '_') : "null");
        return sb.toString();
    }

    private static String sha8(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (int i = 0; i < 4; i++) h.append(String.format("%02x", d[i]));
            return h.toString();
        } catch (Exception e) {
            return "ERR";
        }
    }

    private static String file(Context c, boolean add, File f, StringBuilder sum) {
        try {
            if (add) {
                File p = f.getParentFile();
                if (p != null) p.mkdirs();
                Files.write(f.toPath(), ("v-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
            }
            if (!f.isFile()) return "none";
            String v = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            sum.append(f.getName()).append('=').append(v).append(';');
            return "ok";
        } catch (Throwable t) {
            return "ERR:" + t.getClass().getSimpleName();
        }
    }

    private static String de(Context c, boolean add, StringBuilder sum) {
        try {
            Context dc = c.createDeviceProtectedStorageContext();
            SharedPreferences p = dc.getSharedPreferences("de_login", Context.MODE_PRIVATE);
            if (add) p.edit().putString("token", "de-" + UUID.randomUUID()).commit();
            String v = p.getString("token", null);
            if (v == null) return "none";
            sum.append("de=").append(v).append(';');
            return "ok";
        } catch (Throwable t) {
            return "ERR:" + t.getClass().getSimpleName();
        }
    }

    private static String att(Context c, boolean add, StringBuilder sum) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            File pub = new File(c.getFilesDir(), "att-pub.txt");
            if (add) {
                KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
                g.initialize(new KeyGenParameterSpec.Builder(ATT, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                        .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setAttestationChallenge("hamzad-restore-proof".getBytes(StandardCharsets.UTF_8))
                        .build());
                PublicKey p = g.generateKeyPair().getPublic();
                Files.write(pub.toPath(), Base64.encodeToString(p.getEncoded(), Base64.NO_WRAP).getBytes(StandardCharsets.UTF_8));
            }
            if (!pub.isFile()) return "none";
            if (!ks.containsAlias(ATT)) return "FAIL:key_missing";
            PrivateKey k = (PrivateKey) ks.getKey(ATT, null);
            Certificate[] chain = ks.getCertificateChain(ATT);
            PublicKey p = chain[0].getPublicKey();
            String want = new String(Files.readAllBytes(pub.toPath()), StandardCharsets.UTF_8);
            if (!want.equals(Base64.encodeToString(p.getEncoded(), Base64.NO_WRAP))) return "FAIL:other_key";
            Signature s = Signature.getInstance("SHA256withECDSA");
            s.initSign(k);
            s.update("payload".getBytes(StandardCharsets.UTF_8));
            byte[] sig = s.sign();
            Signature v = Signature.getInstance("SHA256withECDSA");
            v.initVerify(p);
            v.update("payload".getBytes(StandardCharsets.UTF_8));
            if (!v.verify(sig)) return "FAIL:verify";
            sum.append("att=").append(want).append(';');
            return "ok(chain=" + chain.length + ")";
        } catch (Throwable t) {
            return "FAIL:" + t.getClass().getSimpleName();
        }
    }

    @SuppressWarnings("deprecation")
    private static String auth(Context c, boolean add, String tok, StringBuilder sum) {
        File f = new File(c.getFilesDir(), "auth-session.bin");
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (add && tok != null) {
                android.app.KeyguardManager km = (android.app.KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
                if (km == null || !km.isDeviceSecure()) return "nolock";
                KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(AUTH, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setUserAuthenticationRequired(true);
                if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(300, KeyProperties.AUTH_DEVICE_CREDENTIAL | KeyProperties.AUTH_BIOMETRIC_STRONG);
                else b.setUserAuthenticationValidityDurationSeconds(300);
                KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                g.init(b.build());
                SecretKey key = g.generateKey();
                Cipher e = Cipher.getInstance("AES/GCM/NoPadding");
                e.init(Cipher.ENCRYPT_MODE, key);
                byte[] iv = e.getIV();
                byte[] ct = e.doFinal(tok.getBytes(StandardCharsets.UTF_8));
                byte[] out = java.util.Arrays.copyOf(iv, iv.length + ct.length);
                System.arraycopy(ct, 0, out, iv.length, ct.length);
                Files.write(f.toPath(), out);
            }
            if (!f.isFile()) return "none";
            if (!ks.containsAlias(AUTH)) return "FAIL:key_missing";
            SecretKey key = (SecretKey) ks.getKey(AUTH, null);
            byte[] raw = Files.readAllBytes(f.toPath());
            Cipher d = Cipher.getInstance("AES/GCM/NoPadding");
            d.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, raw, 0, 12));
            String v = new String(d.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
            sum.append("auth=").append(v).append(';');
            return "ok";
        } catch (android.security.keystore.UserNotAuthenticatedException e) {
            return "FAIL:not_authenticated";
        } catch (Throwable t) {
            return "FAIL:" + t.getClass().getSimpleName();
        }
    }
}
