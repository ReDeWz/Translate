package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.win32.GlobalHotkeyAction.INVERT_DIRECTION
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction.RECORD_VIEW
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction.TOGGLE_CURTAIN
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GlobalHotkeyManagerTest {
    /** Stands in for RegisterHotKey/GetMessage on the hotkey thread. */
    private class FakePump(private val refused: Map<GlobalHotkeyAction, Int> = emptyMap()) : HotkeyPump {
        val messages = LinkedBlockingQueue<HotkeyMessage>()
        val unregistered = CopyOnWriteArrayList<GlobalHotkeyAction>()
        override fun prepare() = 7
        override fun register(action: GlobalHotkeyAction): Int? = refused[action]
        override fun unregister(action: GlobalHotkeyAction) { unregistered += action }
        override fun next(): HotkeyMessage = messages.take()
        override fun postQuit(threadId: Int) = messages.put(HotkeyMessage.Quit)
    }

    private val logs = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<String>()

    private fun manager(pump: FakePump, onAction: (GlobalHotkeyAction) -> Unit = {}) = GlobalHotkeyManager(
        newPump = { pump }, supported = true, log = { logs += it },
        error = { stage, e -> errors += "$stage ${e.javaClass.simpleName}" }, onAction = onAction,
    )

    private fun GlobalHotkeyManager.awaitUnavailable(count: Int) = runBlocking {
        withTimeout(5_000) { unavailable.first { it.size == count } }
    }

    @Test fun refusedRegistrationsAreExposedByLabelAndLogged() {
        val pump = FakePump(mapOf(TOGGLE_CURTAIN to 1409, RECORD_VIEW to 1409)) // ERROR_HOTKEY_ALREADY_REGISTERED
        val hotkeys = manager(pump)
        assertEquals(emptySet(), hotkeys.unavailable.value)
        hotkeys.start()
        assertEquals(setOf("Alt+Shift+T", "Alt+Shift+G"), hotkeys.awaitUnavailable(2))
        hotkeys.close()
        assertEquals(listOf(
            "event=hotkey_unavailable key=Alt+Shift+T code=1409",
            "event=hotkey_unavailable key=Alt+Shift+G code=1409",
        ), logs)
        // Only hotkeys this thread registered are unregistered.
        assertEquals(GlobalHotkeyAction.entries - setOf(TOGGLE_CURTAIN, RECORD_VIEW), pump.unregistered.toList())
    }

    @Test fun actionExceptionIsLoggedAndTheLoopKeepsDispatching() {
        val pump = FakePump()
        val received = LinkedBlockingQueue<GlobalHotkeyAction>()
        val hotkeys = manager(pump) { action ->
            received.put(action)
            if (action == TOGGLE_CURTAIN) throw IllegalStateException()
        }
        hotkeys.start()
        pump.messages.put(HotkeyMessage.Hotkey(TOGGLE_CURTAIN.id))
        pump.messages.put(HotkeyMessage.Other)
        pump.messages.put(HotkeyMessage.Hotkey(INVERT_DIRECTION.id))
        assertEquals(TOGGLE_CURTAIN, received.poll(5, TimeUnit.SECONDS))
        assertEquals(INVERT_DIRECTION, received.poll(5, TimeUnit.SECONDS))
        hotkeys.close()
        assertEquals(listOf("hotkey_action IllegalStateException"), errors)
        assertTrue(hotkeys.unavailable.value.isEmpty())
    }

    @Test fun aLaterRegistrationOfEveryHotkeyClearsTheUnavailableOnes() {
        var pump = FakePump(mapOf(TOGGLE_CURTAIN to 1409))
        val hotkeys = GlobalHotkeyManager(
            newPump = { pump }, supported = true, log = { logs += it },
            error = { stage, e -> errors += "$stage ${e.javaClass.simpleName}" }, onAction = {},
        )
        hotkeys.start()
        assertEquals(setOf("Alt+Shift+T"), hotkeys.awaitUnavailable(1))
        hotkeys.close()

        // The other application let the key go: every hotkey registers on the next start.
        pump = FakePump()
        hotkeys.start()
        assertEquals(emptySet(), hotkeys.awaitUnavailable(0))
        pump.messages.put(HotkeyMessage.Failed(1400))
        assertEquals(GlobalHotkeyAction.entries.size, hotkeys.awaitUnavailable(GlobalHotkeyAction.entries.size).size)
        hotkeys.close()

        // A clean start after a failed message loop clears the "every hotkey" state too.
        pump = FakePump()
        hotkeys.start()
        assertEquals(emptySet(), hotkeys.awaitUnavailable(0))
        hotkeys.close()
        assertEquals(listOf("event=hotkey_unavailable key=Alt+Shift+T code=1409", "event=hotkey_loop_ended code=1400"), logs)
        assertTrue(errors.isEmpty(), errors.toString())
    }

    @Test fun messageLoopFailureIsLoggedAndLeavesEveryHotkeyUnavailable() {
        val pump = FakePump()
        val hotkeys = manager(pump)
        hotkeys.start()
        pump.messages.put(HotkeyMessage.Failed(1400)) // GetMessage returned -1.
        assertEquals(GlobalHotkeyAction.entries.map { it.shortcutLabel }.toSet(),
            hotkeys.awaitUnavailable(GlobalHotkeyAction.entries.size))
        hotkeys.close()
        assertEquals(listOf("event=hotkey_loop_ended code=1400"), logs)
        assertEquals(GlobalHotkeyAction.entries, pump.unregistered.toList())
    }
}
