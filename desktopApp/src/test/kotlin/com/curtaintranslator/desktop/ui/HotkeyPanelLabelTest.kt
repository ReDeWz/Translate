package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import kotlin.test.*

/** Every global hotkey has a name in the control window's shortcut card; a missing one broke the window. */
class HotkeyPanelLabelTest {
    @Test fun everyHotkeyHasAPanelLabel() {
        val labels = GlobalHotkeyAction.entries.associateWith(::hotkeyPanelLabel)
        assertTrue(labels.values.all { it.isNotBlank() }, "$labels")
        assertEquals(labels.size, labels.values.toSet().size, "labels must be distinct: $labels")
        assertEquals("Depuración", hotkeyPanelLabel(GlobalHotkeyAction.DEBUG_PANEL))
        assertEquals("Grabar", hotkeyPanelLabel(GlobalHotkeyAction.RECORD_VIEW))
    }
}
