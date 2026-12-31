package top.niunaijun.blackbox.fake.device;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

import top.niunaijun.blackbox.core.softks.FullRestore;

/**
 * 0.2.42 (owner 31 Dec, 0.2.41 on the phone: "after restore the copies come back but the apps say
 * you must sign in again").
 *
 * A copy's ANDROID_ID is Hamzad's own value, not the phone's: one random 16-hex id per slot, made
 * the first time a copy of that slot asks, kept in Hamzad's private files
 * ({@code files/device-spoof-android-ids/user-<slot>.id}). That file was never part of a backup, so
 * a restore into another install (the new app id com.tiralta.hamzad, a reinstall, another phone)
 * or into another slot gave every restored copy a NEW ANDROID_ID. Apps that tie their sign-in to
 * the device id (Meta apps, banking/messaging apps with device checks, anything that stores the id
 * next to its token and compares it on start) treat that as a new device and sign out.
 *
 * Now the copy's id travels with it: a backup carries the id the copy saw, a restore writes it
 * here, in the copy's own folder {@code blackbox/keystore/<slot>/<package>/android_id} (the same
 * folder as its software keystore, so a deleted copy takes it into the trash and a new copy in
 * that slot starts with the slot's id again), and the copy reads it before the slot's id. Copies
 * that were never restored have no such file and keep exactly the id they always had.
 */
public final class CopyIdentity {
    public static final String FILE = "android_id";
    /** The backup blob (keys part of the archive). */
    public static final String BLOB = "identity.txt";
    private static final String HEADER = "hamzad-identity-v1";

    private CopyIdentity() {}

    public static File file(int slot, String pkg) {
        return new File(FullRestore.dir(slot, pkg), FILE);
    }

    public static boolean isValid(String id) {
        return id != null && id.matches("[0-9a-f]{16}");
    }

    /** The copy's own id (restored with it), or null when it uses its slot's id. */
    public static String read(int slot, String pkg) {
        if (pkg == null) return null;
        return readFile(file(slot, pkg));
    }

    static String readFile(File f) {
        try {
            if (!f.isFile() || f.length() > 64) return null;
            String v = new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim().toLowerCase(Locale.US);
            return isValid(v) ? v : null;
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    /** Gives the copy its own id (restore; before the copy's first start). */
    public static void write(int slot, String pkg, String id) throws IOException {
        writeFile(FullRestore.dir(slot, pkg), id);
    }

    static void writeFile(File dir, String id) throws IOException {
        String v = id == null ? null : id.trim().toLowerCase(Locale.US);
        if (!isValid(v)) throw new IOException("bad android id");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir " + dir);
        File tmp = new File(dir, FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(v.getBytes(StandardCharsets.US_ASCII));
            out.getFD().sync();
        }
        if (!tmp.renameTo(new File(dir, FILE))) throw new IOException("could not save " + FILE);
    }

    /** The id the copy sees now (its own, else its slot's), for the backup. */
    public static String current(int slot, String pkg) {
        String own = read(slot, pkg);
        if (own != null) return own;
        String s = DeviceSpoofManager.getProfile(slot).androidId;
        return s == null ? null : s.toLowerCase(Locale.US);
    }

    /** Backup blob for the copy, or null when there is no valid id. */
    public static byte[] export(int slot, String pkg) {
        String id = current(slot, pkg);
        return isValid(id) ? encode(id) : null;
    }

    public static byte[] encode(String id) {
        return (HEADER + "\nandroid_id=" + id + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    /** The android id in a backup blob, or null when the blob is not one we understand. */
    public static String decode(byte[] blob) {
        if (blob == null || blob.length > 4096) return null;
        String s = new String(blob, StandardCharsets.US_ASCII);
        String[] lines = s.split("\n");
        if (lines.length < 2 || !HEADER.equals(lines[0].trim())) return null;
        for (String l : lines) {
            l = l.trim();
            if (l.startsWith("android_id=")) {
                String v = l.substring("android_id=".length()).toLowerCase(Locale.US);
                return isValid(v) ? v : null;
            }
        }
        return null;
    }
}
