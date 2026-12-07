package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.util.ReadingLog
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class GlobalHotkeyAction(val id: Int, val vkCode: Int, val shortcutLabel: String) {
    TOGGLE_CURTAIN(1, 0x54, "Alt+Shift+T"),     // T
    INVERT_DIRECTION(2, 0x49, "Alt+Shift+I"),   // I
    TOGGLE_MINIMAL_LINE(3, 0x4C, "Alt+Shift+L"),// L
    FORCE_RESCAN(4, 0x52, "Alt+Shift+R"),       // R
    CAPTURE_MODE(6, 0x50, "Alt+Shift+P"),       // P
    CENTER_CURTAIN(5, 0x43, "Alt+Shift+C"),     // C
    RECORD_VIEW(7, 0x47, "Alt+Shift+G"),        // G
    DEBUG_PANEL(8, 0x44, "Alt+Shift+D"),        // D
    ;

    companion object {
        internal fun fromId(id: Int): GlobalHotkeyAction? = entries.firstOrNull { it.id == id }
    }
}

/** One GetMessage outcome on the hotkey thread. */
internal sealed interface HotkeyMessage {
    class Hotkey(val id: Int) : HotkeyMessage
    data object Other : HotkeyMessage
    data object Quit : HotkeyMessage
    /** GetMessage returned -1; [code] is its GetLastError. */
    class Failed(val code: Int) : HotkeyMessage
}

/** The native side of the hotkey thread. Every call except [postQuit] runs on that thread. */
internal interface HotkeyPump {
    /** Create the calling thread's message queue and return its native thread id. */
    fun prepare(): Int
    /** Null when registered, otherwise the Win32 error code (1409: already registered elsewhere). */
    fun register(action: GlobalHotkeyAction): Int?
    fun unregister(action: GlobalHotkeyAction)
    /** Block for the next message. */
    fun next(): HotkeyMessage
    /** From any thread: end the loop running on [threadId]. */
    fun postQuit(threadId: Int)
}

/**
 * Registers Windows system-wide hotkeys on a dedicated Win32 message-pump thread so the user
 * can toggle, invert, hide toolbar, or force-rescan while reading in any application.
 * Hotkeys that do not work are published by label in [unavailable] and logged, never dropped.
 */
class GlobalHotkeyManager internal constructor(
    private val newPump: () -> HotkeyPump,
    private val supported: Boolean,
    private val log: (String) -> Unit,
    private val error: (String, Throwable) -> Unit,
    private val onAction: (GlobalHotkeyAction) -> Unit,
) : Closeable {

    constructor(onAction: (GlobalHotkeyAction) -> Unit) : this(
        newPump = ::Win32HotkeyPump,
        supported = Win32OverlayBridge.isWindows(),
        log = { ReadingLog.event(it) },
        error = { stage, e -> ReadingLog.error(stage, e) },
        onAction = onAction,
    )

    private val running = AtomicBoolean(false)
    private val nativeThreadId = AtomicInteger(0)
    @Volatile
    private var readyLatch: CountDownLatch? = null
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var pump: HotkeyPump? = null
    private val unavailableLabels = MutableStateFlow<Set<String>>(emptySet())

    /** Labels such as "Alt+Shift+T" of hotkeys that do not work: refused by Windows at
     * registration (usually taken by another application), or every one once the loop failed.
     * Each start replaces it, so a later start that registers every hotkey clears it. */
    val unavailable: StateFlow<Set<String>> = unavailableLabels.asStateFlow()

    fun start() {
        if (!supported) return
        if (!running.compareAndSet(false, true)) return

        val latch = CountDownLatch(1)
        readyLatch = latch
        // A fresh factory per start keeps the thread name; an Error escaping the loop is logged as a crash.
        val thread = CrashReporter.threadFactory("curtain-global-hotkeys", daemon = true).newThread { runMessageLoop(latch) }
        workerThread = thread
        thread.start()
    }

    private fun runMessageLoop(latch: CountDownLatch) {
        val registered = mutableListOf<GlobalHotkeyAction>()
        var current: HotkeyPump? = null
        try {
            current = newPump().also { pump = it }
            // The queue exists before the id is published, so WM_QUIT cannot be lost.
            nativeThreadId.set(current.prepare())
            val refused = LinkedHashSet<String>()
            for (action in GlobalHotkeyAction.entries) {
                val code = current.register(action)
                if (code == null) {
                    registered += action
                } else {
                    refused += action.shortcutLabel
                    log("event=hotkey_unavailable key=${action.shortcutLabel} code=$code")
                }
            }
            unavailableLabels.value = refused
            latch.countDown()
            pumpMessages(current)
        } catch (e: RuntimeException) {
            loopFailed(e)
        } catch (e: LinkageError) {
            loopFailed(e)
        } finally {
            latch.countDown()
            for (action in registered) {
                try {
                    current?.unregister(action)
                } catch (e: RuntimeException) {
                    error("hotkey_unregister", e)
                }
            }
            nativeThreadId.set(0)
            pump = null
        }
    }

    private fun pumpMessages(pump: HotkeyPump) {
        while (running.get()) {
            when (val message = pump.next()) {
                HotkeyMessage.Quit -> return
                is HotkeyMessage.Failed -> {
                    log("event=hotkey_loop_ended code=${message.code}")
                    unavailableLabels.value = ALL_LABELS
                    return
                }
                is HotkeyMessage.Hotkey -> GlobalHotkeyAction.fromId(message.id)?.let(::dispatch)
                HotkeyMessage.Other -> Unit
            }
        }
    }

    /** A failing action is logged; the loop keeps serving the other hotkeys. */
    private fun dispatch(action: GlobalHotkeyAction) {
        try {
            onAction(action)
        } catch (e: Throwable) {
            error("hotkey_action", e)
        }
    }

    private fun loopFailed(e: Throwable) {
        error("hotkey_loop", e)
        unavailableLabels.value = ALL_LABELS
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { readyLatch?.await(500, TimeUnit.MILLISECONDS) }
        val tid = nativeThreadId.get()
        if (tid != 0) {
            try {
                pump?.postQuit(tid)
            } catch (e: RuntimeException) {
                error("hotkey_quit", e)
            }
        }
        runCatching { workerThread?.join(500) }
        workerThread = null
        readyLatch = null
    }

    private companion object {
        val ALL_LABELS: Set<String> = GlobalHotkeyAction.entries.mapTo(LinkedHashSet()) { it.shortcutLabel }
    }
}

private const val MOD_ALT: Int = 0x0001
private const val MOD_SHIFT: Int = 0x0004
private const val MOD_NOREPEAT: Int = 0x4000
private const val WM_HOTKEY: Int = 0x0312
private const val WM_QUIT: Int = 0x0012

/** RegisterHotKey and GetMessage on the hotkey thread; each failure reports its GetLastError. */
private class Win32HotkeyPump : HotkeyPump {
    private val user32 = User32.INSTANCE
    private val user32Ext = Win32OverlayBridge.User32Ext.INSTANCE
    private val msg = WinUser.MSG()

    override fun prepare(): Int {
        user32.PeekMessage(msg, null, 0, 0, 0)
        return Kernel32.INSTANCE.GetCurrentThreadId()
    }

    override fun register(action: GlobalHotkeyAction): Int? {
        var code: Int? = null
        Win32Errors.call("RegisterHotKey", { !it }, { code = it }) {
            user32Ext.RegisterHotKey(null, action.id, MOD_ALT or MOD_SHIFT or MOD_NOREPEAT, action.vkCode)
        }
        return code
    }

    override fun unregister(action: GlobalHotkeyAction) {
        Win32Errors.call("UnregisterHotKey", { !it }) { user32Ext.UnregisterHotKey(null, action.id) }
    }

    override fun next(): HotkeyMessage {
        var code = 0
        val result = Win32Errors.call("GetMessage", { it < 0 }, { code = it }) { user32.GetMessage(msg, null, 0, 0) }
        return when {
            result < 0 -> HotkeyMessage.Failed(code)
            result == 0 -> HotkeyMessage.Quit
            msg.message == WM_HOTKEY -> HotkeyMessage.Hotkey(msg.wParam.toInt())
            else -> HotkeyMessage.Other
        }
    }

    override fun postQuit(threadId: Int) {
        Win32Errors.call("PostThreadMessage", { !it }) {
            user32Ext.PostThreadMessageW(threadId, WM_QUIT, WPARAM(0L), LPARAM(0L))
        }
    }
}
