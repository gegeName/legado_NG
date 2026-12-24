package io.legado.features.playback

import io.legado.features.adskip.UserAdTextRuleSet
import io.legado.features.adskip.UserAdTextRuleSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAdDiagnosticsTest {
    @Test fun continuityRejectsStaleSessionsSeeksGapsAndRuleReloads() {
        val snapshot = UserAdTextRuleSnapshot(1, UserAdTextRuleSet.EMPTY, true)
        val previous = VideoAdDiagnostics.Ticket(1, 1, 1, 1, snapshot)
        val next = previous.copy(sequence = 2)
        assertTrue(next.follows(previous))
        assertFalse(next.copy(session = 2).follows(previous))
        assertFalse(next.copy(seekEpoch = 2).follows(previous))
        assertFalse(next.copy(continuity = 2).follows(previous))
        assertFalse(next.copy(sequence = 3).follows(previous))
        assertFalse(next.copy(rules = snapshot.copy()).follows(previous))
    }
}
