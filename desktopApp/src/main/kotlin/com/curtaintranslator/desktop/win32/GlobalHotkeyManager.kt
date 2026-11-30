package com.curtaintranslator.desktop.win32

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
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
    ;

    companion object {
        internal fun fromId(id: Int): GlobalHotkeyAction? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Registers Windows system-wide hotkeys on a dedicated Win32 message-pump thread so the user
 * can toggle, invert, hide toolbar, or force-rescan while reading in any application.
 */
class GlobalHotkeyManager(
    private val onAction: (GlobalHotkeyAction) -> Unit,
) : Closeable {

    private val running = AtomicBoolean(false)
    private val nativeThreadId = AtomicInteger(0)
    @Volatile
    private var readyLatch: CountDownLatch? = null
    @Volatile
    private var workerThread: Thread? = null

    fun start() {
        if (!Win32OverlayBridge.isWindows()) return
        if (!running.compareAndSet(false, true)) return

        val latch = CountDownLatch(1)
        readyLatch = latch
        val thread = Thread({ runMessageLoop(latch) }, "curtain-global-hotkeys").apply {
            isDaemon = true
        }
        workerThread = thread
        thread.start()
    }

    private fun runMessageLoop(latch: CountDownLatch) {
        val tid = Kernel32.INSTANCE.GetCurrentThreadId()
        nativeThreadId.set(tid)

        val user32Ext = Win32OverlayBridge.User32Ext.INSTANCE
        val registered = mutableListOf<GlobalHotkeyAction>()
        for (action in GlobalHotkeyAction.entries) {
            val ok = runCatching {
                user32Ext.RegisterHotKey(null, action.id, MOD_ALT or MOD_SHIFT or MOD_NOREPEAT, action.vkCode)
            }.getOrDefault(false)
            if (ok) registered.add(action)
        }

        val msg = WinUser.MSG()
        // Force creation of the thread message queue before releasing latch so WM_QUIT cannot be lost
        User32.INSTANCE.PeekMessage(msg, null, 0, 0, 0)
        latch.countDown()

        try {
            while (running.get()) {
                val res = User32.INSTANCE.GetMessage(msg, null, 0, 0)
                if (res <= 0) break
                if (msg.message == WM_HOTKEY) {
                    val id = msg.wParam.toInt()
                    val matched = GlobalHotkeyAction.fromId(id)
                    if (matched != null) {
                        runCatching { onAction(matched) }
                    }
                }
            }
        } finally {
            for (action in registered) {
                runCatching { user32Ext.UnregisterHotKey(null, action.id) }
            }
            nativeThreadId.set(0)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { readyLatch?.await(500, TimeUnit.MILLISECONDS) }
        val tid = nativeThreadId.get()
        if (tid != 0) {
            runCatching {
                Win32OverlayBridge.User32Ext.INSTANCE.PostThreadMessageW(tid, WM_QUIT, WPARAM(0L), LPARAM(0L))
            }
        }
        runCatching { workerThread?.join(500) }
        workerThread = null
        readyLatch = null
    }

    companion object {
        private const val MOD_ALT: Int = 0x0001
        private const val MOD_SHIFT: Int = 0x0004
        private const val MOD_NOREPEAT: Int = 0x4000
        private const val WM_HOTKEY: Int = 0x0312
        private const val WM_QUIT: Int = 0x0012
    }
}
