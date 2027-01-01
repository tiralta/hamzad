package com.velora.mcsmoke;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.UUID;

/**
 * 0.2.46 (owner: a restored copy must look like the same install to its apps on a new phone): the
 * install ids an app keeps in its own data, in the places and formats the usual libraries use, made
 * once on the first start and read back afterwards. Fields of TARGET_STARTED:
 *   fid=<Firebase-installations-like id (files/PersistedInstallation.*.json)>
 *   iid=<Instance-ID-like id (shared_prefs/com.google.android.gms.appid.xml, "|S|id")>
 *   uuid=<an app-generated UUID (shared_prefs/app_install.xml)>
 * Not the real Firebase SDK (the probe has no Firebase project): the same files, so the restore
 * proof shows they come back byte for byte and the copy reads the same values.
 */
final class InstallIdProbe {
    private InstallIdProbe() {}

    private static final String FIS = "PersistedInstallation.W0RFRkFVTFRd+MToxMjM0NTY3ODkwOmFuZHJvaWQ6YWJjZGVm.json";

    static String run(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            File f = new File(c.getFilesDir(), FIS);
            String fid = null;
            if (f.isFile()) {
                String j = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                int i = j.indexOf("\"Fid\":\"");
                if (i >= 0) fid = j.substring(i + 7, j.indexOf('"', i + 7));
            }
            if (fid == null) {
                byte[] b = new byte[16];
                new SecureRandom().nextBytes(b);
                b[0] = (byte) ((b[0] & 0x0f) | 0x70);
                fid = android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING).substring(0, 22);
                try (FileOutputStream o = new FileOutputStream(f)) {
                    o.write(("{\"Fid\":\"" + fid + "\",\"Status\":3,\"AuthToken\":\"t\",\"RefreshToken\":\"r\",\"TokenCreationEpochInSecs\":1,\"ExpiresInSecs\":604800}").getBytes(StandardCharsets.UTF_8));
                }
            }
            sb.append(" fid=").append(fid);
        } catch (Throwable t) {
            sb.append(" fid=ERR:").append(t.getClass().getSimpleName());
        }
        SharedPreferences iid = c.getSharedPreferences("com.google.android.gms.appid", Context.MODE_PRIVATE);
        String id = iid.getString("|S|id", null);
        if (id == null) { id = UUID.randomUUID().toString().replace("-", "").substring(0, 11); iid.edit().putString("|S|id", id).commit(); }
        sb.append(" iid=").append(id);
        SharedPreferences app = c.getSharedPreferences("app_install", Context.MODE_PRIVATE);
        String u = app.getString("uuid", null);
        if (u == null) { u = UUID.randomUUID().toString(); app.edit().putString("uuid", u).commit(); }
        sb.append(" uuid=").append(u);
        return sb.toString();
    }
}
