package top.niunaijun.blackbox.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ProviderMissCacheTest {

    private static final String GSERVICES = "com.google.android.gsf.gservices";

    @Test
    public void unknownAuthorityIsNotAMiss() {
        ProviderMissCache c = new ProviderMissCache(5_000);
        assertFalse(c.isMiss(GSERVICES, 0, 1_000));
        assertFalse(c.isMiss(null, 0, 1_000));
    }

    @Test
    public void missHoldsForTheTtlThenTheEngineIsAskedAgain() {
        ProviderMissCache c = new ProviderMissCache(5_000);
        c.recordMiss(GSERVICES, 0, 10_000);
        assertTrue(c.isMiss(GSERVICES, 0, 10_000));
        assertTrue(c.isMiss(GSERVICES, 0, 14_999));
        assertFalse(c.isMiss(GSERVICES, 0, 15_000));
        // expired entry is dropped: still not a miss later
        assertFalse(c.isMiss(GSERVICES, 0, 15_001));
    }

    @Test
    public void missIsPerAuthorityAndPerUser() {
        ProviderMissCache c = new ProviderMissCache(5_000);
        c.recordMiss(GSERVICES, 0, 10_000);
        assertFalse(c.isMiss("com.google.android.gms.phenotype", 0, 10_001));
        assertFalse(c.isMiss(GSERVICES, 1, 10_001));
        assertTrue(c.isMiss(GSERVICES, 0, 10_001));
    }

    @Test
    public void aNewMissExtendsTheWindow() {
        ProviderMissCache c = new ProviderMissCache(5_000);
        c.recordMiss(GSERVICES, 0, 10_000);
        c.recordMiss(GSERVICES, 0, 14_000);
        assertTrue(c.isMiss(GSERVICES, 0, 18_999));
        assertFalse(c.isMiss(GSERVICES, 0, 19_000));
    }

    @Test
    public void zeroTtlNeverCaches() {
        ProviderMissCache c = new ProviderMissCache(0);
        c.recordMiss(GSERVICES, 0, 10_000);
        assertFalse(c.isMiss(GSERVICES, 0, 10_000));
    }

    @Test
    public void tableIsBounded() {
        ProviderMissCache c = new ProviderMissCache(5_000);
        for (int i = 0; i < ProviderMissCache.MAX_ENTRIES + 10; i++) {
            c.recordMiss("a" + i, 0, 10_000);
        }
        assertTrue(c.isMiss("a" + (ProviderMissCache.MAX_ENTRIES + 9), 0, 10_001));
    }
}
