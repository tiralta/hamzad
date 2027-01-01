package top.niunaijun.blackbox.core.softks;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * bridge 0.2.36d / Tiralta Hamzad 0.2.45 «ضبط کلید» (owner 1 Jan 2027: the Hark copies made before 0.2.9
 * keep their session key in the phone's chip, which can never be exported, and must still come back
 * signed in after the move).
 *
 * A hardware key cannot leave the phone, but it can still be USED there. While capture is on for a
 * copy (flag file {@link #CAPTURE} in its software-keystore folder), the copy's keystore proxy records
 * every operation the copy runs with a key of the phone's keystore:
 *  - decrypt: (alias, mode/padding/MAC length/nonce, AAD, ciphertext) -> plaintext
 *  - encrypt: the same, the other way round (the ciphertext the app stores, with the nonce the
 *    keystore made) -> the plaintext it went in as, so whatever the app writes while capturing can be
 *    read back later
 *  - sign (same message -> the same signature), HMAC verify (message + MAC -> valid)
 * plus each key's characteristics (algorithm, size, purposes, modes). The records are kept per copy,
 * encrypted with the install's master key ({@link #FILE}), and go into the Safe Backup inside its
 * encryption (blob {@link #BLOB}).
 *
 * On restore (Tiralta Hamzad 0.2.45+) {@link #importPlain} makes, for every recorded key the copy has
 * no software key for, a NEW software key with the same alias and characteristics, and keeps the
 * records. An operation on that key whose input exactly matches a record is answered from the record
 * ({@link HybridOp}); everything else (new encryptions, new data) uses the new software key, which the
 * backup carries from then on.
 *
 * Honest limits: only operations seen while capturing come back; a signature over a fresh challenge
 * or a MAC over new data cannot be replayed; a public key the app kept from the old key no longer
 * matches. The records hold the plaintext the app decrypted (its secrets): protected like the rest of
 * the copy's data (master key on the phone, the backup's key/passphrase in the backup).
 *
 * Plain Java (unit tested on the JVM) except the file paths, which come from {@link FullRestore}.
 */
public final class HwOpCache {
    private HwOpCache() {}

    public static final String FILE = "hwops.bin";
    /** Name of the plain record list in a backup's keys part. */
    public static final String BLOB = "hwops.bin";
    public static final String CAPTURE = "hw_capture";

    private static final int MAGIC = 0x485a484f; // "HZHO"
    private static final int VERSION = 1;
    static final int MAX_RECORDS = 4096;
    static final long MAX_TOTAL = 8L << 20;
    static final int MAX_ONE = 512 << 10;

    /** Tags of an operation that decide its result (purpose is kept apart). */
    private static final int[] CANON_TAGS = {
            Km.TAG_BLOCK_MODE, Km.TAG_DIGEST, Km.TAG_PADDING, Km.TAG_RSA_OAEP_MGF_DIGEST,
            Km.TAG_ASSOCIATED_DATA, Km.TAG_NONCE, Km.TAG_MAC_LENGTH,
    };

    /** A recorded hardware key: its alias as the copy names it, and its characteristics. */
    public static final class KeyInfo {
        public final String alias;
        public final int securityLevel;
        public final List<Km.Param> authorizations;

        public KeyInfo(String alias, int securityLevel, List<Km.Param> authorizations) {
            this.alias = alias;
            this.securityLevel = securityLevel;
            this.authorizations = authorizations == null ? new ArrayList<>() : new ArrayList<>(authorizations);
        }
    }

    /** One recorded operation, stored the way it will be asked for again. */
    public static final class Rec {
        public final String alias;
        public final int purpose;
        public final byte[] canon;
        public final byte[] aad;
        public final byte[] input;
        public final byte[] signature;
        public final byte[] output;
        public final long at;

        public Rec(String alias, int purpose, byte[] canon, byte[] aad, byte[] input, byte[] signature, byte[] output, long at) {
            this.alias = alias;
            this.purpose = purpose;
            this.canon = nz(canon);
            this.aad = nz(aad);
            this.input = nz(input);
            this.signature = nz(signature);
            this.output = nz(output);
            this.at = at;
        }

        boolean sameQuestion(Rec o) {
            return alias.equals(o.alias) && purpose == o.purpose && Arrays.equals(canon, o.canon)
                    && Arrays.equals(aad, o.aad) && Arrays.equals(input, o.input) && Arrays.equals(signature, o.signature);
        }

        long size() {
            return alias.length() + canon.length + aad.length + input.length + signature.length + output.length + 32;
        }
    }

    public static final class State {
        public final LinkedHashMap<String, KeyInfo> keys = new LinkedHashMap<>();
        public final List<Rec> recs = new ArrayList<>();

        public int count() {
            return recs.size();
        }

        public boolean covers(String alias) {
            if (alias == null) return false;
            for (Rec r : recs) if (r.alias.equals(alias)) return true;
            return false;
        }
    }

    private static byte[] nz(byte[] b) {
        return b == null ? new byte[0] : b;
    }

    // ------------------------------------------------------------------ pure rules

    /** The parameters of an operation that decide its result, in a fixed order (purpose left out). */
    public static byte[] canon(List<Km.Param> op) {
        List<Km.Param> keep = new ArrayList<>();
        if (op != null) {
            for (Km.Param p : op) {
                for (int t : CANON_TAGS) if (p.tag == t) { keep.add(p); break; }
            }
        }
        keep.sort(Comparator.<Km.Param>comparingInt(p -> p.tag).thenComparingLong(p -> p.num)
                .thenComparing(p -> p.blob == null ? "" : java.util.Base64.getEncoder().encodeToString(p.blob)));
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream o = new DataOutputStream(bo);
            for (Km.Param p : keep) writeParam(o, p);
            o.flush();
            return bo.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The record an operation leaves (null: nothing worth keeping). [op] = the request's parameters,
     * [out] = the parameters the keystore returned (the nonce it made for an encryption).
     */
    public static Rec toRecord(String alias, int purpose, List<Km.Param> op, List<Km.Param> out,
                               byte[] aad, byte[] input, byte[] signature, byte[] output, long now) {
        if (alias == null) return null;
        switch (purpose) {
            case Km.PURPOSE_DECRYPT:
                return new Rec(alias, Km.PURPOSE_DECRYPT, canon(op), aad, input, null, output, now);
            case Km.PURPOSE_ENCRYPT: {
                // stored as the decryption that will be asked for: the ciphertext with the nonce used
                List<Km.Param> all = new ArrayList<>();
                if (op != null) all.addAll(op);
                if (!Km.has(all, Km.TAG_NONCE) && out != null) {
                    Km.Param n = Km.find(out, Km.TAG_NONCE);
                    if (n != null) all.add(n);
                }
                return new Rec(alias, Km.PURPOSE_DECRYPT, canon(all), aad, output, null, input, now);
            }
            case Km.PURPOSE_SIGN:
                return new Rec(alias, Km.PURPOSE_SIGN, canon(op), aad, input, null, output, now);
            case Km.PURPOSE_VERIFY:
                return new Rec(alias, Km.PURPOSE_VERIFY, canon(op), aad, input, signature, new byte[0], now);
            default:
                return null;
        }
    }

    /** Adds [r] (an older answer to the same question is replaced), then trims to the caps (oldest first). */
    public static void add(State s, KeyInfo key, Rec r) {
        if (key != null && key.alias != null && !s.keys.containsKey(key.alias)) s.keys.put(key.alias, key);
        if (r == null || r.size() > MAX_ONE) return;
        for (int i = 0; i < s.recs.size(); i++) {
            if (s.recs.get(i).sameQuestion(r)) {
                s.recs.remove(i);
                break;
            }
        }
        s.recs.add(r);
        long total = 0;
        for (Rec x : s.recs) total += x.size();
        while (!s.recs.isEmpty() && (s.recs.size() > MAX_RECORDS || total > MAX_TOTAL)) {
            total -= s.recs.remove(0).size();
        }
    }

    /** The recorded answer, or null. A matching HMAC verify answers an empty array (valid). */
    public static byte[] lookup(State s, String alias, int purpose, byte[] canon, byte[] aad, byte[] input, byte[] signature) {
        if (s == null || alias == null) return null;
        Rec q = new Rec(alias, purpose, canon, aad, input, purpose == Km.PURPOSE_VERIFY ? signature : null, null, 0);
        for (int i = s.recs.size() - 1; i >= 0; i--) {
            Rec r = s.recs.get(i);
            if (r.sameQuestion(q)) return r.output.clone();
        }
        return null;
    }

    // ------------------------------------------------------------------ encoding

    public static byte[] encode(State s) {
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream o = new DataOutputStream(bo);
            o.writeInt(MAGIC);
            o.writeInt(VERSION);
            o.writeInt(s.keys.size());
            for (KeyInfo k : s.keys.values()) {
                o.writeUTF(k.alias);
                o.writeInt(k.securityLevel);
                o.writeInt(k.authorizations.size());
                for (Km.Param p : k.authorizations) writeParam(o, p);
            }
            o.writeInt(s.recs.size());
            for (Rec r : s.recs) {
                o.writeUTF(r.alias);
                o.writeInt(r.purpose);
                writeBytes(o, r.canon);
                writeBytes(o, r.aad);
                writeBytes(o, r.input);
                writeBytes(o, r.signature);
                writeBytes(o, r.output);
                o.writeLong(r.at);
            }
            o.flush();
            return bo.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static State decode(byte[] b) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(b));
        if (in.readInt() != MAGIC) throw new IOException("not a hardware-op cache");
        int v = in.readInt();
        if (v != VERSION) throw new IOException("hardware-op cache version " + v);
        State s = new State();
        int nk = in.readInt();
        if (nk < 0 || nk > 4096) throw new IOException("bad key count");
        for (int i = 0; i < nk; i++) {
            String a = in.readUTF();
            int sl = in.readInt();
            int np = in.readInt();
            if (np < 0 || np > 256) throw new IOException("bad parameter count");
            List<Km.Param> ps = new ArrayList<>();
            for (int j = 0; j < np; j++) ps.add(readParam(in));
            s.keys.put(a, new KeyInfo(a, sl, ps));
        }
        int nr = in.readInt();
        if (nr < 0 || nr > MAX_RECORDS * 2) throw new IOException("bad record count");
        for (int i = 0; i < nr; i++) {
            String a = in.readUTF();
            int p = in.readInt();
            s.recs.add(new Rec(a, p, readBytes(in), readBytes(in), readBytes(in), readBytes(in), readBytes(in), in.readLong()));
        }
        return s;
    }

    private static void writeParam(DataOutputStream o, Km.Param p) throws IOException {
        o.writeInt(p.tag);
        o.writeInt(p.kind);
        o.writeLong(p.num);
        o.writeInt(p.blob == null ? -1 : p.blob.length);
        if (p.blob != null) o.write(p.blob);
    }

    private static Km.Param readParam(DataInputStream in) throws IOException {
        int tag = in.readInt();
        int kind = in.readInt();
        long num = in.readLong();
        int n = in.readInt();
        byte[] blob = null;
        if (n >= 0) {
            if (n > MAX_ONE) throw new IOException("parameter too large");
            blob = new byte[n];
            in.readFully(blob);
        }
        return new Km.Param(tag, kind, num, blob);
    }

    private static void writeBytes(DataOutputStream o, byte[] b) throws IOException {
        o.writeInt(b.length);
        o.write(b);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > MAX_ONE) throw new IOException("record too large");
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    // ------------------------------------------------------------------ the copy's file

    private static File file(int slot, String pkg) {
        return new File(FullRestore.dir(slot, pkg), FILE);
    }

    public static boolean captureOn(int slot, String pkg) {
        return pkg != null && new File(FullRestore.dir(slot, pkg), CAPTURE).isFile();
    }

    public static void setCapture(int slot, String pkg, boolean on) throws IOException {
        File d = FullRestore.dir(slot, pkg);
        File f = new File(d, CAPTURE);
        if (on) {
            if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) throw new IOException("mkdir " + d);
            try (FileOutputStream o = new FileOutputStream(f)) {
                o.write(String.valueOf(System.currentTimeMillis()).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
        } else if (f.exists() && !f.delete()) {
            throw new IOException("delete " + f);
        }
    }

    private static final Map<String, Object[]> sLoaded = new java.util.concurrent.ConcurrentHashMap<>();

    /** The copy's records (null: none). Re-read when the file changed. */
    public static State load(int slot, String pkg) {
        File f = file(slot, pkg);
        if (!f.isFile()) return null;
        String stamp = f.lastModified() + ":" + f.length();
        Object[] c = sLoaded.get(f.getPath());
        if (c != null && stamp.equals(c[0])) return (State) c[1];
        try {
            State s = decode(FullRestore.master().open(Files.readAllBytes(f.toPath())));
            sLoaded.put(f.getPath(), new Object[]{stamp, s});
            return s;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    public static int count(int slot, String pkg) {
        State s = load(slot, pkg);
        return s == null ? 0 : s.count();
    }

    public static boolean covers(int slot, String pkg, String alias) {
        State s = load(slot, pkg);
        return s != null && s.covers(alias);
    }

    /** Records one operation (under the copy's lock; several processes of a copy may write). */
    public static synchronized void record(int slot, String pkg, KeyInfo key, Rec r) throws IOException {
        File d = FullRestore.dir(slot, pkg);
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) throw new IOException("mkdir " + d);
        try (RandomAccessFile lock = new RandomAccessFile(new File(d, FILE + ".lock"), "rw");
             FileLock ignored = lock.getChannel().lock()) {
            sLoaded.remove(file(slot, pkg).getPath());
            State s = load(slot, pkg);
            if (s == null) s = new State();
            add(s, key, r);
            write(slot, pkg, s);
        }
    }

    private static void write(int slot, String pkg, State s) throws IOException {
        File f = file(slot, pkg);
        File tmp = new File(f.getParentFile(), FILE + ".tmp" + System.nanoTime());
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(FullRestore.master().seal(encode(s)));
            o.getFD().sync();
        } catch (GeneralSecurityException e) {
            tmp.delete();
            throw new IOException(e);
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new IOException("rename " + f);
        }
        sLoaded.remove(f.getPath());
    }

    /**
     * 0.2.46 (restore into an existing copy, «ادغام نسخه‌های تکراری»): the records of [older] and
     * [newer] together (plain, either may be null). Same question: the newer answer wins; keys of
     * both are kept. Null when both are null or unreadable.
     */
    public static byte[] mergePlain(byte[] older, byte[] newer) {
        State out = new State();
        boolean any = false;
        for (byte[] b : new byte[][]{older, newer}) {
            if (b == null) continue;
            State s;
            try {
                s = decode(b);
            } catch (IOException | RuntimeException e) {
                continue;
            }
            any = true;
            for (KeyInfo k : s.keys.values()) out.keys.put(k.alias, k);
            for (Rec r : s.recs) add(out, null, r);
        }
        return any ? encode(out) : null;
    }

    /** Plain records for the encrypted backup, or null when the copy has none. */
    public static byte[] exportPlain(int slot, String pkg) {
        State s = load(slot, pkg);
        return s == null || (s.recs.isEmpty() && s.keys.isEmpty()) ? null : encode(s);
    }

    /** Re-key: the records go (the copy's chip keys are gone; it signs in once and makes software keys). */
    public static void clear(int slot, String pkg) throws IOException {
        File f = file(slot, pkg);
        if (f.exists() && !f.delete()) throw new IOException("delete " + f);
        sLoaded.remove(f.getPath());
        setCapture(slot, pkg, false);
    }

    /**
     * Restore (Tiralta Hamzad 0.2.45+): keeps the records (re-encrypted for this install) and makes a
     * software key for every recorded key the copy has no live software key for. Returns how many
     * software keys were made.
     */
    public static int importPlain(int slot, String pkg, byte[] plain) throws IOException {
        State in = decode(plain);
        File d = FullRestore.dir(slot, pkg);
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) throw new IOException("mkdir " + d);
        write(slot, pkg, in);
        SoftKeyStore store = FullRestore.store(slot, pkg);
        int made = 0;
        long now = System.currentTimeMillis();
        for (KeyInfo k : in.keys.values()) {
            if (store.live(k.alias) != null) continue;
            try {
                int level = k.securityLevel == Km.SL_STRONGBOX ? Km.SL_STRONGBOX : Km.SL_TEE;
                store.put(SoftCrypto.generate(k.alias, standIn(k.authorizations), level, now));
                made++;
            } catch (Km.Error e) {
                // an algorithm software cannot make: its recorded answers stay unused
            }
        }
        return made;
    }

    /** The characteristics a stand-in software key is made with (the real key's, minus what only the chip had). */
    static List<Km.Param> standIn(List<Km.Param> auths) {
        List<Km.Param> out = new ArrayList<>();
        for (Km.Param p : auths) {
            if (p.tag == Km.TAG_ATTESTATION_CHALLENGE || p.tag == Km.TAG_ATTESTATION_APPLICATION_ID
                    || p.tag == Km.TAG_DEVICE_UNIQUE_ATTESTATION) continue;
            out.add(p);
        }
        return out;
    }
}
