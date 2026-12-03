package com.curtaintranslator.desktop.win32

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScrollIntentHookTest {
    @Test fun classifiesVerticalAndHorizontalWheelButNotOtherMouseMessages() {
        assertTrue(isWheelIntent(0x020A))
        assertTrue(isWheelIntent(0x020E))
        assertFalse(isWheelIntent(0x0200)) // Move
        assertFalse(isWheelIntent(0x0201)) // Button down
    }

    @Test fun classifiesOnlyNavigationKeyDowns() {
        val navigation = intArrayOf(0x21, 0x22, 0x26, 0x28, 0x20, 0x24, 0x23)
        for (vk in navigation) {
            assertTrue(isNavigationIntent(0x0100) { vk }, "WM_KEYDOWN: $vk")
            assertTrue(isNavigationIntent(0x0104) { vk }, "WM_SYSKEYDOWN: $vk")
            assertFalse(isNavigationIntent(0x0101) { error("Key-up data must not be read") })
            assertFalse(isNavigationIntent(0x0105) { error("Key-up data must not be read") })
        }
        for (vk in intArrayOf(0x41, 0x0D, 0x10, 0x25, 0x27)) {
            assertFalse(isNavigationIntent(0x0100) { vk })
        }
    }
}
