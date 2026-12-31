package top.niunaijun.blackbox.core.softks;

import java.io.File;
import java.io.IOException;
import java.util.List;

import top.niunaijun.blackbox.core.env.BEnvironment;

/**
 * Where the software keystore of a copy lives: {@code blackbox/keystore/<slot>/<package>/}
 * (Hamzad's own folder, outside the copy's data, so clearing or reinstalling the app inside the
 * copy never touches it), with the install's master key in {@code blackbox/keystore/.master}.
 * Used by the copy's process (IKeystoreServiceProxy) and by the host (switch, backup, restore).
 */
public final class FullRestore {
    private FullRestore() {}

    private static volatile MasterKey sMaster;

    public static File root() {
        return new File(BEnvironment.getVirtualRoot(), "keystore");
    }

    public static File dir(int slot, String pkg) {
        return new File(new File(root(), String.valueOf(slot)), pkg);
    }

    public static MasterKey master() throws IOException {
        MasterKey m = sMaster;
        if (m == null) {
            synchronized (FullRestore.class) {
                if (sMaster == null) sMaster = MasterKey.load(root());
                m = sMaster;
            }
        }
        return m;
    }

    public static SoftKeyStore store(int slot, String pkg) throws IOException {
        return new SoftKeyStore(dir(slot, pkg), master());
    }

    public static boolean isOn(int slot, String pkg) {
        return FullRestoreFlag.isOn(dir(slot, pkg));
    }

    public static void setOn(int slot, String pkg, boolean on) throws IOException {
        FullRestoreFlag.set(dir(slot, pkg), on);
    }

    /** Plain key list for the encrypted backup, or null when the copy keeps no software keys. */
    public static byte[] exportPlain(int slot, String pkg) throws IOException {
        File d = dir(slot, pkg);
        if (!new File(d, SoftKeyStore.FILE).isFile()) return null;
        return store(slot, pkg).exportPlain();
    }

    /** Restore: writes the key list (re-encrypted with this install's key); an older file is kept aside. */
    public static void importPlain(int slot, String pkg, byte[] plain, String stamp) throws IOException {
        store(slot, pkg).importPlain(plain, stamp);
    }

    // ---- 0.2.44: where each new key of a copy went, and keys a restored copy looked for in vain ----

    public static final String ROUTES = "routes.txt";
    public static final String MISSING = "missing_after_restore.txt";
    public static final String RESTORED = "restored_from.txt";
    public static final String LEGACY = "legacy_used.txt";
    private static final int NOTE_CAP = 32 * 1024;

    /** One line per alias, the newest decision kept: "alias<TAB>SOFTWARE|REAL<TAB>reason". Written by the copy's process. */
    public static void recordRoute(int slot, String pkg, String alias, String target, String reason) {
        if (alias == null || alias.indexOf('\n') >= 0 || alias.indexOf('\t') >= 0) return;
        try {
            File d = dir(slot, pkg);
            java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
            for (String l : readLines(new File(d, ROUTES))) {
                int t = l.indexOf('\t');
                if (t > 0) m.put(l.substring(0, t), l.substring(t + 1));
            }
            m.remove(alias);
            m.put(alias, target + "\t" + (reason == null ? "" : reason.replace('\t', ' ').replace('\n', ' ')));
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : m.entrySet()) sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            if (sb.length() > NOTE_CAP) return;
            writeAtomic(new File(d, ROUTES), sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /** alias -> "TARGET<TAB>reason" for [pkg] in [slot]. */
    public static java.util.Map<String, String> routes(int slot, String pkg) {
        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
        for (String l : readLines(new File(dir(slot, pkg), ROUTES))) {
            int t = l.indexOf('\t');
            if (t > 0) m.put(l.substring(0, t), l.substring(t + 1));
        }
        return m;
    }

    /** A restore put this copy's keys here (stamp, e.g. the job id): from now on keys it looks for in vain are noted. */
    public static void markRestored(int slot, String pkg, String stamp) {
        try {
            writeAtomic(new File(dir(slot, pkg), RESTORED), stamp + "\t" + System.currentTimeMillis() + "\n");
            new File(dir(slot, pkg), MISSING).delete();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isRestored(int slot, String pkg) {
        return new File(dir(slot, pkg), RESTORED).isFile();
    }

    /** The copy (after a restore) asked for a key that is neither in software nor in this phone's keystore. */
    public static void noteMissing(int slot, String pkg, String alias) {
        appendOnce(new File(dir(slot, pkg), MISSING), alias);
    }

    /** The copy made [alias] right after not finding it (check-then-create of a brand-new key): not a lost key. */
    public static void unnoteMissing(int slot, String pkg, String alias) {
        try {
            File f = new File(dir(slot, pkg), MISSING);
            List<String> l = readLines(f);
            if (!l.remove(alias)) return;
            StringBuilder sb = new StringBuilder();
            for (String a : l) sb.append(a).append('\n');
            writeAtomic(f, sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /** Aliases a restored copy looked for and did not find (the key stayed in the old phone's chip). */
    public static List<String> missing(int slot, String pkg) {
        return readLines(new File(dir(slot, pkg), MISSING));
    }

    /** The copy used a key made before 0.2.9 (no namespace, shared, in the phone's chip). */
    public static void noteLegacy(int slot, String pkg, String alias) {
        appendOnce(new File(dir(slot, pkg), LEGACY), alias);
    }

    public static List<String> legacyUsed(int slot, String pkg) {
        return readLines(new File(dir(slot, pkg), LEGACY));
    }

    /**
     * bridge 0.2.36d «ساخت دوباره‌ی کلیدهای ورود»: the copy's chip keys were removed (its own) or
     * hidden from it (the shared pre-0.2.9 ones), so the notes that said it keeps keys in the chip go:
     * the shared-key note and every REAL routing line.
     */
    public static void forgetChipNotes(int slot, String pkg) {
        File d = dir(slot, pkg);
        new File(d, LEGACY).delete();
        sNoted.clear();
        try {
            StringBuilder sb = new StringBuilder();
            for (String l : readLines(new File(d, ROUTES))) {
                int t = l.indexOf('\t');
                if (t > 0 && l.startsWith("REAL", t + 1)) continue;
                sb.append(l).append('\n');
            }
            if (new File(d, ROUTES).isFile()) writeAtomic(new File(d, ROUTES), sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static final java.util.Set<String> sNoted = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private static void appendOnce(File f, String alias) {
        if (alias == null || alias.indexOf('\n') >= 0) return;
        if (!sNoted.add(f.getPath() + "\n" + alias)) return;
        try {
            if (readLines(f).contains(alias) || f.length() > NOTE_CAP) return;
            File p = f.getParentFile();
            if (p != null && !p.isDirectory()) p.mkdirs();
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f, true)) {
                o.write((alias + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    static List<String> readLines(File f) {
        List<String> out = new java.util.ArrayList<>();
        if (f == null || !f.isFile()) return out;
        try {
            for (String l : new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                if (!l.isEmpty()) out.add(l);
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static void writeAtomic(File f, String text) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.isDirectory() && !p.mkdirs() && !p.isDirectory()) throw new IOException("mkdir " + p);
        File tmp = new File(p, f.getName() + ".tmp" + System.nanoTime());
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) {
            o.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new IOException("rename " + f);
        }
    }

    public static int liveKeys(int slot, String pkg) {
        try {
            File d = dir(slot, pkg);
            if (!new File(d, SoftKeyStore.FILE).isFile()) return 0;
            return store(slot, pkg).liveCount();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * A copy was removed (or is replaced by a restore): its folder is renamed aside, never
     * deleted, so a new copy in the same slot starts without the old copy's keys.
     */
    public static boolean moveAside(int slot, String pkg, String stamp) {
        File d = dir(slot, pkg);
        if (!d.exists()) return true;
        File dest = new File(new File(root(), "removed"), slot + "/" + pkg + "." + stamp);
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        return d.renameTo(dest);
    }
}
