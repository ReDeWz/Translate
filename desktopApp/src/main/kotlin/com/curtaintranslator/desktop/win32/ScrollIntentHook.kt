package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.ScrollIntentSignal
import com.curtaintranslator.desktop.util.ReadingLog
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
import java.io.Closeable
import java.lang.ref.Reference
import java.util.concurrent.atomic.AtomicBoolean

internal fun isWheelIntent(message: Int) = message == 0x020A || message == 0x020E

internal inline fun isNavigationIntent(message: Int, virtualKey: () -> Int): Boolean =
    (message == WinUser.WM_KEYDOWN || message == WinUser.WM_SYSKEYDOWN) && when (virtualKey()) {
        0x21, 0x22, 0x26, 0x28, 0x20, 0x24, 0x23 -> true // Page Up/Down, Up/Down, Space, Home, End
        else -> false
    }

/** Both low-level callbacks run on the installing thread; neither consumes any input. */
internal class ScrollIntentHook : Closeable {
    private val failureLogged = AtomicBoolean()
    private var loop: Loop? = null
    private var closed = false

    @Synchronized fun start(): ScrollIntentSignal {
        stop()
        val signal = ScrollIntentSignal()
        if (!closed && Platform.isWindows()) {
            try {
                loop = Loop(signal).also { it.thread.start() }
            } catch (_: RuntimeException) {
                unavailable()
            }
        }
        return signal
    }

    @Synchronized fun stop() {
        loop?.stop()
        loop = null
    }

    @Synchronized override fun close() {
        closed = true
        stop()
    }

    private fun unavailable() {
        if (failureLogged.compareAndSet(false, true)) {
            ReadingLog.event("event=scroll_hook available=false")
        }
    }

    private inner class Loop(private val signal: ScrollIntentSignal) {
        val thread = Thread(::run, "curtain-scroll-intent").apply { isDaemon = true }
        private val lifecycle = Any()
        private var stopped = false
        private var threadId = 0

        private fun run() {
            try {
                val user = User32.INSTANCE
                val kernel = Kernel32.INSTANCE
                val msg = WinUser.MSG()
                // Publish the thread ID only once PostThreadMessage can reach its queue.
                user.PeekMessage(msg, null, 0, 0, 0)
                synchronized(lifecycle) {
                    if (stopped) return
                    threadId = kernel.GetCurrentThreadId()
                }
                pump(user, kernel, msg)
            } catch (_: RuntimeException) {
                unavailable()
            } catch (_: LinkageError) {
                unavailable()
            } finally {
                synchronized(lifecycle) {
                    signal.installed = false
                    threadId = 0
                }
            }
        }

        private fun pump(user: User32, kernel: Kernel32, msg: WinUser.MSG) {
            val module = kernel.GetModuleHandle(null)
            val keyMessage = KeyMessage()
            val mouse = RawHook { code, wParam, lParam ->
                if (code == 0 && isWheelIntent(wParam.toInt())) signal.record()
                user.CallNextHookEx(null, code, wParam, lParam)
            }
            val keyboard = RawHook { code, wParam, lParam ->
                if (code == 0 && isNavigationIntent(wParam.toInt()) { keyMessage.readVk(lParam.toLong()) }) {
                    signal.record()
                }
                user.CallNextHookEx(null, code, wParam, lParam)
            }
            val mouseHook = user.SetWindowsHookEx(WinUser.WH_MOUSE_LL, mouse, module, 0)
            try {
                check(mouseHook?.pointer != null)
                val keyHook = user.SetWindowsHookEx(WinUser.WH_KEYBOARD_LL, keyboard, module, 0)
                try {
                    check(keyHook?.pointer != null)
                    synchronized(lifecycle) {
                        if (stopped) return
                        signal.installed = true
                    }
                    // The thread owns no windows; GetMessage itself dispatches the sent hook callbacks.
                    while (true) {
                        val result = user.GetMessage(msg, null, 0, 0)
                        if (result == 0) break
                        check(result > 0)
                    }
                } finally {
                    signal.installed = false
                    if (keyHook?.pointer != null) user.UnhookWindowsHookEx(keyHook)
                }
            } finally {
                try {
                    if (mouseHook?.pointer != null) user.UnhookWindowsHookEx(mouseHook)
                } finally {
                    Reference.reachabilityFence(keyboard)
                    Reference.reachabilityFence(mouse)
                }
            }
        }

        fun stop() {
            synchronized(lifecycle) {
                stopped = true
                signal.installed = false
                if (threadId != 0) {
                    User32.INSTANCE.PostThreadMessage(threadId, WinUser.WM_QUIT, WPARAM(0), LPARAM(0))
                }
            }
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    // Accept the original LPARAM so JNA need not materialize either hook structure.
    private fun interface RawHook : WinUser.HOOKPROC {
        fun callback(code: Int, wParam: WPARAM, lParam: LPARAM): LRESULT
    }

    private class KeyMessage : Pointer(0) {
        fun readVk(address: Long): Int {
            peer = address
            // vkCode is the first DWORD in KBDLLHOOKSTRUCT. No other fields are read.
            return getInt(0)
        }
    }
}
