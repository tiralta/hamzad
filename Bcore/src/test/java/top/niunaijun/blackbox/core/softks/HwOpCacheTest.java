package top.niunaijun.blackbox.core.softks;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** «ضبط کلید»: recorded chip operations answered by the software stand-in (JVM). */
public class HwOpCacheTest {
    private static List<Km.Param> op(int purpose, byte[] nonce) {
        List<Km.Param> p = new ArrayList<>();
        p.add(Km.Param.of(Km.TAG_PURPOSE, purpose));
        p.add(Km.Param.of(Km.TAG_BLOCK_MODE, Km.MODE_GCM));
        p.add(Km.Param.of(Km.TAG_PADDING, Km.PAD_NONE));
        if (nonce != null) p.add(Km.Param.bytes(Km.TAG_NONCE, nonce));
        p.add(Km.Param.of(Km.TAG_MAC_LENGTH, 128));
        return p;
    }

    private static byte[] run(SoftCrypto.Op o, byte[] in) throws Km.Error {
        byte[] a = o.update(in);
        byte[] b = o.finish(null, null);
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    @Test
    public void encryptRecordedInOldAppDecryptsWithTheStandIn() throws Exception {
        long now = System.currentTimeMillis();
        // the "chip" key of the old app (a software key here; its material never reaches the stand-in)
        SoftKey chip = SoftCrypto.generate("hark_session", SoftKeystoreTest.aesGcm(256), Km.SL_TEE, now);
        byte[] token = "session-token-123".getBytes(StandardCharsets.UTF_8);
        List<Km.Param> enc = op(Km.PURPOSE_ENCRYPT, null);
        SoftCrypto.Op e = SoftCrypto.begin(chip, enc);
        byte[] ct = run(e, token);
        HwOpCache.State s = new HwOpCache.State();
        HwOpCache.add(s, new HwOpCache.KeyInfo("hark_session", Km.SL_TEE, chip.authorizations),
                HwOpCache.toRecord("hark_session", Km.PURPOSE_ENCRYPT, enc, e.outParams, null, token, null, ct, now));
        byte[] nonce = Km.find(e.outParams, Km.TAG_NONCE).blob;

        // carried in the backup (plain inside it), read back on the new phone
        HwOpCache.State back = HwOpCache.decode(HwOpCache.encode(s));
        assertEquals(1, back.count());
        assertTrue(back.covers("hark_session"));
        SoftKey standIn = SoftCrypto.generate("hark_session", HwOpCache.standIn(back.keys.get("hark_session").authorizations), Km.SL_TEE, now);

        List<Km.Param> dec = op(Km.PURPOSE_DECRYPT, nonce);
        HybridOp h = new HybridOp(SoftCrypto.begin(standIn, dec), back, "hark_session", dec);
        assertArrayEquals(token, run(h, ct));
        assertTrue(h.replayed);

        // a new value the app encrypts after the restore uses the stand-in itself
        byte[] fresh = "rotated".getBytes(StandardCharsets.UTF_8);
        SoftCrypto.Op e2 = SoftCrypto.begin(standIn, enc);
        byte[] ct2 = run(e2, fresh);
        List<Km.Param> dec2 = op(Km.PURPOSE_DECRYPT, Km.find(e2.outParams, Km.TAG_NONCE).blob);
        HybridOp h2 = new HybridOp(SoftCrypto.begin(standIn, dec2), back, "hark_session", dec2);
        assertArrayEquals(fresh, run(h2, ct2));
        assertFalse(h2.replayed);

        // a chip ciphertext never seen while capturing cannot be answered
        SoftCrypto.Op e3 = SoftCrypto.begin(chip, enc);
        byte[] ct3 = run(e3, "unseen".getBytes(StandardCharsets.UTF_8));
        List<Km.Param> dec3 = op(Km.PURPOSE_DECRYPT, Km.find(e3.outParams, Km.TAG_NONCE).blob);
        HybridOp h3 = new HybridOp(SoftCrypto.begin(standIn, dec3), back, "hark_session", dec3);
        try {
            run(h3, ct3);
            fail("unseen chip ciphertext must not decrypt");
        } catch (Km.Error expected) {
            assertEquals(Km.ERR_VERIFICATION_FAILED, expected.code);
        }
    }

    @Test
    public void decryptRecordMatchesOnlyTheSameQuestion() {
        HwOpCache.State s = new HwOpCache.State();
        byte[] n = new byte[12];
        List<Km.Param> dec = op(Km.PURPOSE_DECRYPT, n);
        HwOpCache.add(s, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{1, 2}, null, new byte[]{9}, 1));
        byte[] c = HwOpCache.canon(dec);
        assertArrayEquals(new byte[]{9}, HwOpCache.lookup(s, "a", Km.PURPOSE_DECRYPT, c, null, new byte[]{1, 2}, null));
        assertNull(HwOpCache.lookup(s, "b", Km.PURPOSE_DECRYPT, c, null, new byte[]{1, 2}, null));
        assertNull(HwOpCache.lookup(s, "a", Km.PURPOSE_DECRYPT, c, new byte[]{7}, new byte[]{1, 2}, null));
        assertNull(HwOpCache.lookup(s, "a", Km.PURPOSE_DECRYPT, HwOpCache.canon(op(Km.PURPOSE_DECRYPT, new byte[]{1})), null, new byte[]{1, 2}, null));
        // the same question again keeps one record
        HwOpCache.add(s, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{1, 2}, null, new byte[]{9}, 2));
        assertEquals(1, s.count());
    }

    @Test
    public void canonIgnoresPurposeAndOrder() {
        List<Km.Param> a = op(Km.PURPOSE_ENCRYPT, new byte[]{5});
        List<Km.Param> b = new ArrayList<>(op(Km.PURPOSE_DECRYPT, new byte[]{5}));
        java.util.Collections.reverse(b);
        assertArrayEquals(HwOpCache.canon(a), HwOpCache.canon(b));
    }

    /** 0.2.46: records of an existing copy and of the restored backup are merged, none lost. */
    @Test
    public void mergeKeepsBoth() throws Exception {
        List<Km.Param> dec = op(Km.PURPOSE_DECRYPT, new byte[]{5});
        HwOpCache.State a = new HwOpCache.State();
        HwOpCache.add(a, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{1}, null, new byte[]{11}, 1));
        HwOpCache.add(a, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{3}, null, new byte[]{33}, 1));
        HwOpCache.State b = new HwOpCache.State();
        HwOpCache.add(b, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{2}, null, new byte[]{22}, 2));
        HwOpCache.add(b, null, HwOpCache.toRecord("a", Km.PURPOSE_DECRYPT, dec, null, null, new byte[]{3}, null, new byte[]{44}, 2));
        HwOpCache.State m = HwOpCache.decode(HwOpCache.mergePlain(HwOpCache.encode(a), HwOpCache.encode(b)));
        byte[] c = HwOpCache.canon(dec);
        assertArrayEquals(new byte[]{11}, HwOpCache.lookup(m, "a", Km.PURPOSE_DECRYPT, c, new byte[0], new byte[]{1}, null));
        assertArrayEquals(new byte[]{22}, HwOpCache.lookup(m, "a", Km.PURPOSE_DECRYPT, c, new byte[0], new byte[]{2}, null));
        assertArrayEquals(new byte[]{44}, HwOpCache.lookup(m, "a", Km.PURPOSE_DECRYPT, c, new byte[0], new byte[]{3}, null));
        assertArrayEquals(HwOpCache.encode(a), HwOpCache.mergePlain(HwOpCache.encode(a), null));
        org.junit.Assert.assertNull(HwOpCache.mergePlain(null, new byte[]{1, 2, 3}));
    }
}
