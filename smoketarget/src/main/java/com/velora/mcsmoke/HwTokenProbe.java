package com.velora.mcsmoke;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * bridge 0.2.36d / Tiralta Hamzad 0.2.45 (owner 1 Jan 2027): like Hark's copies made before 0.2.9,
 * a signed-in session token stored ENCRYPTED under an AES-256/GCM key of the Android Keystore
 * ("mcsmoke_hwleg"; CI makes it as a shared pre-0.2.9 key in the phone's keystore, so the copy finds
 * it there). Inactive until CI writes the marker "hw-add" into the files dir.
 *  - hw-session.bin: iv(12) + ciphertext of the token; decrypted on every start
 *  - hw-rot.bin: a value re-encrypted on every start (an app that refreshes its token)
 * When the session cannot be decrypted (key gone or wrong) the probe "logs in again": it makes the
 * key if missing (that is a key generation: hwgen=1) and a new token.
 * Reports " hwtok=<new|ok|relogin|none>:<sha8 of token> hwrot=<ok:sha8|none|FAIL:x> hwrotNew=<sha8>
 * hwkey=<yes|no> hwgen=<0|1> hwerr=<first error>".
 */
final class HwTokenProbe {
    private HwTokenProbe() {}

    static final String ALIAS = "mcsmoke_hwleg";

    static String run(Context c) {
        File marker = new File(c.getFilesDir(), "hw-add");
        File ses = new File(c.getFilesDir(), "hw-session.bin");
        File rot = new File(c.getFilesDir(), "hw-rot.bin");
        boolean add = marker.exists();
        if (add) marker.delete();
        if (!add && !ses.isFile()) return " hwtok=none";
        StringBuilder sb = new StringBuilder();
        String err = "-";
        int gen = 0;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            SecretKey key = (SecretKey) ks.getKey(ALIAS, null);
            sb.append(" hwkey=").append(key != null ? "yes" : "no");
            String state;
            String tok = null;
            if (ses.isFile() && key != null) {
                try {
                    tok = dec(key, Files.readAllBytes(ses.toPath()));
                } catch (Throwable t) {
                    err = "tok:" + t.getClass().getSimpleName();
                }
            } else if (ses.isFile()) {
                err = "tok:key_missing";
            }
            if (tok != null) {
                state = "ok";
            } else {
                // first sign-in (marker) or a sign-in again (the stored session cannot be read)
                if (key == null) {
                    key = make();
                    gen = 1;
                }
                tok = "hwsession-" + UUID.randomUUID();
                Files.write(ses.toPath(), enc(key, tok));
                rot.delete();
                state = add ? "new" : "relogin";
            }
            sb.append(" hwtok=").append(state).append(':').append(sha8(tok));
            if (rot.isFile()) {
                try {
                    sb.append(" hwrot=ok:").append(sha8(dec(key, Files.readAllBytes(rot.toPath()))));
                } catch (Throwable t) {
                    sb.append(" hwrot=FAIL:").append(t.getClass().getSimpleName());
                    if ("-".equals(err)) err = "rot:" + t.getClass().getSimpleName();
                }
            } else {
                sb.append(" hwrot=none");
            }
            String nv = "rot-" + UUID.randomUUID();
            Files.write(rot.toPath(), enc(key, nv));
            sb.append(" hwrotNew=").append(sha8(nv));
        } catch (Throwable t) {
            sb.append(" hwtok=FAIL:").append(t.getClass().getSimpleName());
            err = "probe:" + t.getClass().getSimpleName() + ":" + String.valueOf(t.getMessage()).replace(' ', '_');
        }
        sb.append(" hwgen=").append(gen).append(" hwerr=").append(err.length() > 120 ? err.substring(0, 120) : err);
        return sb.toString();
    }

    private static SecretKey make() throws Exception {
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return g.generateKey();
    }

    private static byte[] enc(SecretKey key, String v) throws Exception {
        Cipher e = Cipher.getInstance("AES/GCM/NoPadding");
        e.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = e.getIV();
        byte[] ct = e.doFinal(v.getBytes(StandardCharsets.UTF_8));
        byte[] out = java.util.Arrays.copyOf(iv, iv.length + ct.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return out;
    }

    private static String dec(SecretKey key, byte[] raw) throws Exception {
        Cipher d = Cipher.getInstance("AES/GCM/NoPadding");
        d.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, raw, 0, 12));
        return new String(d.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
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
}
