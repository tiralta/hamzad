package top.niunaijun.blackbox.core.softks;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * «ضبط کلید» (see {@link HwOpCache}): an operation on the software stand-in of a recorded hardware
 * key. All input is collected; at finish an exactly matching recorded operation answers (the result
 * the phone's chip gave in the old app), anything else runs on the software key.
 */
public final class HybridOp extends SoftCrypto.Op {
    private final SoftCrypto.Op soft;
    private final HwOpCache.State cache;
    private final String alias;
    private final int purpose;
    private final byte[] canon;
    private final ByteArrayOutputStream aad = new ByteArrayOutputStream();
    private final ByteArrayOutputStream in = new ByteArrayOutputStream();
    private boolean dataSeen;
    /** True after a finish that was answered from the records (for the log / tests). */
    public boolean replayed;

    public interface Listener {
        void replayed(String alias);
    }

    /** Told (alias) whenever a recorded answer was given (the copy's log). */
    public static volatile Listener sListener;

    public HybridOp(SoftCrypto.Op soft, HwOpCache.State cache, String alias, List<Km.Param> op) {
        this.soft = soft;
        this.cache = cache;
        this.alias = alias;
        Integer p = Km.intOf(op, Km.TAG_PURPOSE);
        this.purpose = p == null ? -1 : p;
        this.canon = HwOpCache.canon(op);
        outParams.addAll(soft.outParams);
    }

    /** Whether operations of [purpose] can be answered from records at all. */
    public static boolean replayable(int purpose) {
        return purpose == Km.PURPOSE_DECRYPT || purpose == Km.PURPOSE_SIGN || purpose == Km.PURPOSE_VERIFY;
    }

    @Override
    public void updateAad(byte[] a) throws Km.Error {
        check();
        if (dataSeen) throw new Km.Error(Km.ERR_INVALID_ARGUMENT, "AAD after data");
        if (a != null) write(aad, a);
    }

    @Override
    public byte[] update(byte[] input) throws Km.Error {
        check();
        dataSeen = true;
        if (input != null) write(in, input);
        return new byte[0];
    }

    @Override
    public byte[] finish(byte[] input, byte[] signature) throws Km.Error {
        check();
        end();
        if (input != null) write(in, input);
        byte[] a = aad.toByteArray();
        byte[] data = in.toByteArray();
        byte[] hit = HwOpCache.lookup(cache, alias, purpose, canon, a, data, signature);
        if (hit != null) {
            replayed = true;
            Listener l = sListener;
            if (l != null) {
                try {
                    l.replayed(alias);
                } catch (RuntimeException ignored) {
                }
            }
            return hit;
        }
        if (a.length > 0) soft.updateAad(a);
        return soft.finish(data, signature);
    }

    @Override
    public void abort() throws Km.Error {
        super.abort();
        try {
            soft.abort();
        } catch (Km.Error ignored) {
        }
    }

    private static void write(ByteArrayOutputStream o, byte[] b) throws Km.Error {
        if (o.size() + (long) b.length > HwOpCache.MAX_ONE * 8L) throw new Km.Error(Km.ERR_INVALID_INPUT_LENGTH, "too much input");
        o.write(b, 0, b.length);
    }
}
