package io.github.akane599.umbra

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StealthTest {

    @Test
    fun stealthActionIsRegisteredAndNotSafeAction() {
        assertTrue(PanelService.ACTION_STEALTH in PanelService.ALL_ACTIONS)
        assertFalse(PanelService.ACTION_STEALTH in PanelService.SAFE_ACTIONS)
    }
}
