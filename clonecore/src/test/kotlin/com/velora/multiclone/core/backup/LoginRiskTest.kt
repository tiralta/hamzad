package com.velora.multiclone.core.backup

import org.junit.Assert.assertEquals
import org.junit.Test

class LoginRiskTest {
    private fun e(fr: Boolean = true, hw: Boolean? = false, why: List<String> = emptyList()) =
        BackupManifest.Entry("com.hark.android", 3, "Hark", fullRestore = fr, hardwareKeys = hw, hardwareKeyReasons = why)

    @Test
    fun table() {
        data class Case(val entry: BackupManifest.Entry, val missing: List<String>, val want: List<LoginRisk.Reason>)
        val cases = listOf(
            Case(e(), emptyList(), emptyList()),
            Case(e(hw = null), emptyList(), emptyList()), // older backup: nothing known, nothing claimed
            Case(e(hw = true, why = listOf("algorithm 33 not emulated")), emptyList(), listOf(LoginRisk.Reason.CHIP)),
            Case(e(hw = true, why = listOf(LoginRisk.LEGACY_REASON)), emptyList(), listOf(LoginRisk.Reason.LEGACY)),
            Case(e(hw = true, why = listOf(LoginRisk.LEGACY_REASON, "made before full restore")), emptyList(), listOf(LoginRisk.Reason.LEGACY, LoginRisk.Reason.CHIP)),
            Case(e(), listOf("hark_better_auth_session_token_v1"), listOf(LoginRisk.Reason.MISSING)),
            Case(e(fr = false, hw = null), emptyList(), listOf(LoginRisk.Reason.FULL_RESTORE_OFF)),
            Case(e(fr = false, hw = false), emptyList(), emptyList()),
        )
        for (c in cases) assertEquals(c.toString(), c.want, LoginRisk.reasons(c.entry, c.missing))
        val lines = LoginRisk.lines(cases.map { it.entry }) { emptyList() }
        assertEquals(LoginRisk.Reason.CHIP, LoginRisk.parse(lines.first())!!.second.first())
    }
}
