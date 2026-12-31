package com.velora.mcsmoke;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

/**
 * 0.2.22 delete-data-wipe smoke: a fake "signed-in mail account" inside a copy, the way an app
 * like a mail client keeps its login: SharedPreferences (token + address), a SQLite row, a
 * session file. With the marker file "login-add" (written by the host's DeleteWipeSmokeActivity)
 * the copy creates them once. Every start reports
 *   login=prefs:<token8|none>,db:<rows|none|ERR>,file:<token8|none>
 * A copy that was deleted and cloned again must report login=prefs:none,db:none,file:none.
 */
final class LoginProbe {
    private LoginProbe() {}

    static String run(Context c) {
        StringBuilder sb = new StringBuilder(" login=");
        try {
            File add = new File(c.getFilesDir(), "login-add");
            if (add.exists()) {
                add.delete();
                String tok = UUID.randomUUID().toString();
                c.getSharedPreferences("mail_login", Context.MODE_PRIVATE).edit()
                        .putString("token", tok).putString("email", "smoke@mail.test").commit();
                SQLiteDatabase db = c.openOrCreateDatabase("mail.db", Context.MODE_PRIVATE, null);
                try {
                    db.execSQL("CREATE TABLE IF NOT EXISTS acct(email TEXT, token TEXT)");
                    db.execSQL("INSERT INTO acct VALUES(?, ?)", new Object[]{"smoke@mail.test", tok});
                } finally {
                    db.close();
                }
                Files.write(new File(c.getFilesDir(), "session.txt").toPath(), tok.getBytes(StandardCharsets.UTF_8));
                sb.insert(0, " loginAdded=true");
            }
            SharedPreferences p = c.getSharedPreferences("mail_login", Context.MODE_PRIVATE);
            String pt = p.getString("token", null);
            sb.append("prefs:").append(pt == null ? "none" : pt.substring(0, 8));
            sb.append(",db:");
            if (!c.getDatabasePath("mail.db").exists()) {
                sb.append("none");
            } else {
                try (SQLiteDatabase db = c.openOrCreateDatabase("mail.db", Context.MODE_PRIVATE, null);
                     Cursor cur = db.rawQuery("SELECT count(*) FROM acct", null)) {
                    sb.append(cur.moveToFirst() ? cur.getInt(0) : 0);
                } catch (Throwable t) {
                    sb.append("ERR");
                }
            }
            File f = new File(c.getFilesDir(), "session.txt");
            String ft = f.isFile() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : null;
            sb.append(",file:").append(ft == null ? "none" : ft.substring(0, Math.min(8, ft.length())));
        } catch (Throwable t) {
            sb.append("ERR:").append(t.getClass().getSimpleName());
        }
        sb.append(bound(c));
        return sb.toString();
    }

    static final String BOUND_ALIAS = "mcsmoke_bound_session";

    /**
     * 0.2.42 (owner: after a restore the apps ask to sign in again): a session the way many apps
     * keep one: the token encrypted with an Android Keystore AES key, stored with the ANDROID_ID it
     * was made on; on start the app signs out when the key is gone, the value does not decrypt or
     * the ANDROID_ID changed. Created with the mail login ("login-add"). Reports
     *   aid=<ANDROID_ID> bound=ok|none|FAIL:key_missing|FAIL:decrypt|FAIL:aid_changed
     */
    static String bound(Context c) {
        StringBuilder sb = new StringBuilder();
        String aid;
        try {
            aid = android.provider.Settings.Secure.getString(c.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable t) {
            aid = "ERR";
        }
        sb.append(" aid=").append(aid);
        File f = new File(c.getFilesDir(), "bound-session.bin");
        File aidFile = new File(c.getFilesDir(), "bound-aid.txt");
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            String tok = c.getSharedPreferences("mail_login", Context.MODE_PRIVATE).getString("token", null);
            if (!f.isFile()) {
                if (tok == null) return sb.append(" bound=none").toString();
                javax.crypto.KeyGenerator g = javax.crypto.KeyGenerator.getInstance(
                        android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                g.init(new android.security.keystore.KeyGenParameterSpec.Builder(BOUND_ALIAS,
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256).build());
                javax.crypto.SecretKey key = g.generateKey();
                javax.crypto.Cipher e = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                e.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
                byte[] iv = e.getIV();
                byte[] ct = e.doFinal(tok.getBytes(StandardCharsets.UTF_8));
                byte[] out = java.util.Arrays.copyOf(iv, iv.length + ct.length);
                System.arraycopy(ct, 0, out, iv.length, ct.length);
                Files.write(f.toPath(), out);
                Files.write(aidFile.toPath(), String.valueOf(aid).getBytes(StandardCharsets.UTF_8));
                return sb.append(" bound=ok").toString();
            }
            javax.crypto.SecretKey key = ks.containsAlias(BOUND_ALIAS) ? (javax.crypto.SecretKey) ks.getKey(BOUND_ALIAS, null) : null;
            if (key == null) return sb.append(" bound=FAIL:key_missing").toString();
            String v;
            try {
                byte[] raw = Files.readAllBytes(f.toPath());
                javax.crypto.Cipher d = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                d.init(javax.crypto.Cipher.DECRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, raw, 0, 12));
                v = new String(d.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                return sb.append(" bound=FAIL:decrypt").toString();
            }
            if (tok == null || !tok.equals(v)) return sb.append(" bound=FAIL:value").toString();
            String was = aidFile.isFile() ? new String(Files.readAllBytes(aidFile.toPath()), StandardCharsets.UTF_8).trim() : "";
            if (!was.equals(String.valueOf(aid))) return sb.append(" bound=FAIL:aid_changed").toString();
            sb.append(" bound=ok");
        } catch (Throwable t) {
            sb.append(" bound=FAIL:").append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }
}
