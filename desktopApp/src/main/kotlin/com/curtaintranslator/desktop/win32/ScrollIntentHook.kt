package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.ScrollIntentSignal
import com.curtaintranslator.desktop.util.ReadingLog
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.io.Closeable
import java.lang.ref.Reference
import java.util.concurrent.atomic.AtomicBoolean

private const val WM_TIMER = 0x0113
private const val LIVENESS_CHECK_MS = 1_000

internal fun isWheelIntent(message: Int) = message == 0x020A || message == 0x020E

internal inline fun isNavigationIntent(message: Int, virtualKey: () -> Int): Boolean =
    (message == WinUser.WM_KEYDOWN || message == WinUser.WM_SYSKEYDOWN) && when (virtualKey()) {
        0x21, 0x22, 0x26, 0x28, 0x20, 0x24, 0x23 -> true // Page Up/Down, Up/Down, Space, Home, End
        else -> false
    }

/** A hook message loop on its own thread. [requestQuit] only posts WM_QUIT; it never waits. */
internal interface HookLoop {
    val thread: Thread
    fun requestQuit()
}

/**
 * Windows silently removes a low-level hook whose callback is too slow. If the system keeps
 * receiving input while no callback arrives, treat the hook as dead and stop waking fast for it
 * (logged once); a later callback proves it alive again. Ticks are wrapping GetTickCount values.
 */
internal class HookLiveness(
    private val signal: ScrollIntentSignal,
    private val deadAfterMs: Int = 5_000,
    private val active: () -> Boolean = { true },
    private val log: (String) -> Unit = ReadingLog::event,
) {
    @Volatile private var lastCallbackTick = 0
    @Volatile var dead = false
        private set
    private val logged = AtomicBoolean()

    /** Hook callbacks and the installation itself. */
    fun callback(tick: Int) {
        lastCallbackTick = tick
        if (dead && active()) {
            dead = false
            signal.installed = true
        }
    }

    fun check(lastInputTick: Int) {
        val silentMs = lastInputTick - lastCallbackTick
        if (dead || silentMs <= deadAfterMs) return
        dead = true
        signal.installed = false
        if (logged.compareAndSet(false, true)) log("event=scroll_hook alive=false silentMs=$silentMs")
    }
}

/** Both low-level callbacks run on the installing thread; neither consumes any input.
 * Installed once per active curtain: rescans reuse it, and nothing ever joins its thread. */
internal class ScrollIntentHook(
    private val newLoop: ((ScrollIntentSignal) -> HookLoop)? = null,
) : Closeable {
    private val failureLogged = AtomicBoolean()
    private var loop: HookLoop? = null
    private var signal: ScrollIntentSignal? = null
    private var closed = false

    /** The first call installs the hook; later calls (every rescan) return the same signal
     * without touching the hook thread, unless that thread has already ended. */
    @Synchronized fun start(): ScrollIntentSignal {
        signal?.let { current -> if (loop?.thread?.isAlive != false) return current }
        stop()
        val created = ScrollIntentSignal()
        if (!closed && (newLoop != null || Platform.isWindows())) {
            try {
                loop = (newLoop?.invoke(created) ?: Loop(created)).also { it.thread.start() }
            } catch (e: RuntimeException) {
                unavailable(e)
            }
        }
        signal = created
        return created
    }

    /** The curtain closed or the app exits: post WM_QUIT and return. The daemon thread unhooks
     * and ends on its own, so the caller (often the EDT) never waits for it. */
    @Synchronized fun stop() {
        loop?.requestQuit()
        loop = null
        signal = null
    }

    @Synchronized override fun close() {
        closed = true
        stop()
    }

    /** Logged once per hook: the camera falls back to its idle cadence without intents. */
    private fun unavailable(e: Throwable) {
        if (failureLogged.compareAndSet(false, true)) {
            ReadingLog.error("scroll_hook", e)
            ReadingLog.event("event=scroll_hook available=false")
        }
    }

    private inner class Loop(private val signal: ScrollIntentSignal) : HookLoop {
        override val thread = Thread(::run, "curtain-scroll-intent").apply { isDaemon = true }
        private val lifecycle = Any()
        @Volatile private var stopped = false
        private var threadId = 0
        private val liveness = HookLiveness(signal, active = { !stopped })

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
            } catch (e: RuntimeException) {
                unavailable(e)
            } catch (e: LinkageError) {
                unavailable(e)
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
                liveness.callback(kernel.GetTickCount())
                if (code == 0 && isWheelIntent(wParam.toInt())) signal.record()
                user.CallNextHookEx(null, code, wParam, lParam)
            }
            val keyboard = RawHook { code, wParam, lParam ->
                liveness.callback(kernel.GetTickCount())
                if (code == 0 && isNavigationIntent(wParam.toInt()) { keyMessage.readVk(lParam.toLong()) }) {
                    signal.record()
                }
                user.CallNextHookEx(null, code, wParam, lParam)
            }
            val mouseHook = Win32Errors.call("SetWindowsHookEx", { it?.pointer == null }) {
                user.SetWindowsHookEx(WinUser.WH_MOUSE_LL, mouse, module, 0)
            }
            try {
                check(mouseHook?.pointer != null)
                val keyHook = Win32Errors.call("SetWindowsHookEx", { it?.pointer == null }) {
                    user.SetWindowsHookEx(WinUser.WH_KEYBOARD_LL, keyboard, module, 0)
                }
                try {
                    check(keyHook?.pointer != null)
                    synchronized(lifecycle) {
                        if (stopped) return
                        liveness.callback(kernel.GetTickCount())
                        signal.installed = true
                    }
                    // A thread timer (no window) posts WM_TIMER to this queue once per second.
                    // Without it no dead hook is ever detected; the intents themselves still work.
                    val timer = Win32Errors.call("SetTimer", { it.toLong() == 0L }) {
                        Timers.INSTANCE.SetTimer(null, BaseTSD.ULONG_PTR(0), LIVENESS_CHECK_MS, null)
                    }
                    if (timer.toLong() == 0L) ReadingLog.event("event=scroll_hook liveness=false")
                    val input = WinUser.LASTINPUTINFO()
                    try {
                        // The thread owns no windows; GetMessage itself dispatches the sent hook callbacks.
                        while (true) {
                            val result = Win32Errors.call("GetMessage", { it < 0 }) { user.GetMessage(msg, null, 0, 0) }
                            if (result == 0) break
                            check(result > 0)
                            if (msg.message == WM_TIMER && user.GetLastInputInfo(input)) liveness.check(input.dwTime)
                        }
                    } finally {
                        if (timer.toLong() != 0L) Timers.INSTANCE.KillTimer(null, timer)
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

        override fun requestQuit() {
            synchronized(lifecycle) {
                stopped = true
                signal.installed = false
                if (threadId != 0) {
                    User32.INSTANCE.PostThreadMessage(threadId, WinUser.WM_QUIT, WPARAM(0), LPARAM(0))
                }
            }
        }
    }

    @Suppress("FunctionName")
    private interface Timers : StdCallLibrary {
        fun SetTimer(hWnd: HWND?, id: BaseTSD.ULONG_PTR, elapseMs: Int, callback: Pointer?): BaseTSD.ULONG_PTR
        fun KillTimer(hWnd: HWND?, id: BaseTSD.ULONG_PTR): Boolean

        companion object {
            val INSTANCE: Timers = Native.load("user32", Timers::class.java, W32APIOptions.DEFAULT_OPTIONS)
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
