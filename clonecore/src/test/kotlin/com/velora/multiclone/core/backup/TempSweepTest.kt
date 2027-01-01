package com.velora.multiclone.core.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempSweepTest {
    private val min = 60_000L

    @Test fun backupLeftoversGo() {
        assertTrue(TempSweep.shouldDelete("safe-1735000000000.hzb", 0))
        assertTrue(TempSweep.shouldDelete("safe-1.hzb", 10 * min))
    }

    @Test fun aFileTheUserIsRestoringStays() {
        assertFalse(TempSweep.shouldDelete("restore-1735000000000.hzb", 0))
        assertFalse(TempSweep.shouldDelete("picked-1735000000000.hzb", 30 * min))
        assertFalse(TempSweep.shouldDelete("restore-1.hzb", TempSweep.STALE_MS - 1))
    }

    @Test fun oldDownloadsGo() {
        assertTrue(TempSweep.shouldDelete("restore-1.hzb", TempSweep.STALE_MS))
        assertTrue(TempSweep.shouldDelete("picked-1.hzb", 2 * TempSweep.STALE_MS))
        assertTrue(TempSweep.shouldDelete("other.bin", TempSweep.STALE_MS))
        assertFalse(TempSweep.shouldDelete("other.bin", 0))
    }
}
