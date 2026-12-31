package com.velora.mcsmoke;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.Context;
import android.os.Bundle;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

/**
 * 0.2.43 smoke (a slot's Google services in a backup): CI has no real Google account, so this
 * stands in for one. With the marker file "gacct-add" (put into this copy's files by the smoke
 * script through run-as) the copy adds an account of Google's type "com.google" to its slot, with
 * a password standing in for the Google master token, and keeps name + password in its own files
 * ("gacct-expected", restored with the copy's data). In the slot the account belongs to Google Play
 * services (the authenticator of "com.google"), so a backup carries it with the slot's Google
 * services, not with this copy. Every start reports, read BEFORE anything is added:
 *   gacct=<n>  gacctOk=ok|missing|differs|none  [gacctAdded=true|false]
 * A copy restored together with its slot's Google services reports gacct=1 gacctOk=ok.
 */
final class GoogleStandInProbe {
    static final String TYPE = "com.google";

    private GoogleStandInProbe() {}

    static String run(Context c) {
        StringBuilder sb = new StringBuilder();
        try {
            AccountManager am = AccountManager.get(c);
            File add = new File(c.getFilesDir(), "gacct-add");
            File expected = new File(c.getFilesDir(), "gacct-expected");
            Account[] list = am.getAccountsByType(TYPE);
            sb.append(" gacct=").append(list.length);
            String want = expected.exists() ? new String(Files.readAllBytes(expected.toPath()), StandardCharsets.UTF_8) : null;
            if (want == null) {
                sb.append(" gacctOk=none");
            } else {
                String[] np = want.split("\n");
                Account mine = null;
                for (Account a : list) if (np.length == 2 && np[0].equals(a.name)) mine = a;
                String pw = mine == null ? null : am.getPassword(mine);
                sb.append(" gacctOk=").append(mine == null ? "missing" : np[1].equals(pw) ? "ok" : "differs");
            }
            if (add.exists()) {
                add.delete();
                String r = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                String name = "hz.standin." + r + "@gmail.com";
                String pw = "standin-master-" + r;
                Bundle data = new Bundle();
                data.putString("services", "hz-standin");
                boolean ok = am.addAccountExplicitly(new Account(name, TYPE), pw, data);
                Files.write(expected.toPath(), (name + "\n" + pw).getBytes(StandardCharsets.UTF_8));
                sb.append(" gacctAdded=").append(ok);
            }
        } catch (Throwable t) {
            sb.append(" gacct=ERR:").append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }
}
