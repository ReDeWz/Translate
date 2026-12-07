package com.curtaintranslator.desktop.win32

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.Window

/**
 * Win32 JNA bridge powering Windows 11 native overlay capabilities:
 * - `WDA_EXCLUDEFROMCAPTURE` (0x11): hides overlay windows from screen capture (zero flicker, zero feedback loop)
 * - `WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW`: 100% solid opaque
 *   typography with 100% full-screen click-through & scroll-through (no 0.8 opacity cap!)
 */
object Win32OverlayBridge {

    const val WDA_NONE: Int = 0x00000000
    const val WDA_MONITOR: Int = 0x00000001
    const val WDA_EXCLUDEFROMCAPTURE: Int = 0x00000011

    private const val WS_EX_TRANSPARENT: Int = 0x00000020
    private const val WS_EX_TOOLWINDOW: Int = 0x00000080
    private const val WS_EX_LAYERED: Int = 0x00080000
    private const val WS_EX_NOACTIVATE: Int = 0x08000000

    private val HWND_TOPMOST = HWND(Pointer.createConstant(-1L))
    private const val SWP_NOSIZE: Int = 0x0001
    private const val SWP_NOMOVE: Int = 0x0002
    private const val SWP_NOACTIVATE: Int = 0x0010
    private const val SWP_FRAMECHANGED: Int = 0x0020

    interface User32Ext : StdCallLibrary {
        fun SetWindowDisplayAffinity(hWnd: HWND, dwAffinity: Int): Boolean
        fun RegisterHotKey(hWnd: HWND?, id: Int, fsModifiers: Int, vk: Int): Boolean
        fun UnregisterHotKey(hWnd: HWND?, id: Int): Boolean
        fun PostThreadMessageW(idThread: Int, msg: Int, wParam: WPARAM, lParam: LPARAM): Boolean

        companion object {
            val INSTANCE: User32Ext = Native.load("user32", User32Ext::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }

    fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("windows")

    fun getHwnd(window: Window): HWND? {
        if (!isWindows() || !window.isDisplayable) return null
        return guarded("overlay_hwnd", null) {
            Native.getComponentPointer(window)?.let(::HWND)
        }
    }

    // EDT-owned. Delayed Swing restyling must not silently hide a window during a snip.
    private val snipWindows = java.util.WeakHashMap<Window, Boolean>()
    private fun affinity(window: Window) = if (snipWindows.containsKey(window)) WDA_NONE else WDA_EXCLUDEFROMCAPTURE

    /** Change only capture visibility; do not change click-through, focus or Z-order. */
    fun setSnipVisible(window: Window, visible: Boolean): Boolean {
        val hwnd = getHwnd(window) ?: return false
        if (visible) snipWindows[window] = true else snipWindows.remove(window)
        return guarded("overlay_affinity", false) { setAffinity(hwnd, window) }
    }

    // Every failure below logs its GetLastError (rate-limited); the Boolean results keep their
    // meaning, so callers that ignore them still leave a trace.
    private fun setAffinity(hwnd: HWND, window: Window): Boolean =
        Win32Errors.call("SetWindowDisplayAffinity", { !it }) {
            User32Ext.INSTANCE.SetWindowDisplayAffinity(hwnd, affinity(window))
        }

    private fun setExtendedStyle(hwnd: HWND, style: (Int) -> Int) {
        val current = Win32Errors.callZeroAmbiguous("GetWindowLong") {
            User32.INSTANCE.GetWindowLong(hwnd, WinUser.GWL_EXSTYLE)
        }
        Win32Errors.callZeroAmbiguous("SetWindowLong") {
            User32.INSTANCE.SetWindowLong(hwnd, WinUser.GWL_EXSTYLE, style(current))
        }
    }

    private fun setTopmost(hwnd: HWND, flags: Int): Boolean =
        Win32Errors.call("SetWindowPos", { !it }) {
            User32.INSTANCE.SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, flags)
        }

    /** A missing export or JNA failure is logged by stage instead of vanishing. */
    private inline fun <T> guarded(stage: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (e: RuntimeException) {
        Win32Errors.exception(stage, e)
        fallback
    } catch (e: LinkageError) {
        Win32Errors.exception(stage, e)
        fallback
    }

    /**
     * Excludes [window] from all screen capture APIs (BitBlt, Robot, WGC) while keeping it
     * 100% visible to the user's eyes on screen.
     */
    fun excludeFromCapture(window: Window): Boolean {
        return setSnipVisible(window, false)
    }

    /**
     * Configures Window A as a topmost, non-activating, taskbar-hidden, 100% click-through &
     * scroll-through layered window excluded from screen capture.
     */
    fun applyClickThroughOverlay(window: Window): Boolean {
        val hwnd = getHwnd(window) ?: return false
        return guarded("overlay_style", false) {
            setExtendedStyle(hwnd) { currentStyle ->
                currentStyle or
                    WS_EX_LAYERED or
                    WS_EX_TRANSPARENT or
                    WS_EX_NOACTIVATE or
                    WS_EX_TOOLWINDOW
            }
            setTopmost(hwnd, SWP_NOMOVE or SWP_NOSIZE or SWP_NOACTIVATE or SWP_FRAMECHANGED)
            setAffinity(hwnd, window)
        }
    }

    /**
     * Configures Window B (draggable bar/pill) and Window C (quick popup) as topmost,
     * taskbar-hidden, non-stealing floating interactive windows excluded from screen capture.
     */
    fun applyFloatingInteractiveWindow(window: Window, noActivate: Boolean = true): Boolean {
        val hwnd = getHwnd(window) ?: return false
        return guarded("overlay_style", false) {
            setExtendedStyle(hwnd) { currentStyle ->
                var desiredStyle = (currentStyle and WS_EX_TRANSPARENT.inv()) or WS_EX_TOOLWINDOW
                if (noActivate) {
                    desiredStyle = desiredStyle or WS_EX_NOACTIVATE
                }
                desiredStyle
            }
            setTopmost(hwnd, SWP_NOMOVE or SWP_NOSIZE or SWP_NOACTIVATE or SWP_FRAMECHANGED)
            setAffinity(hwnd, window)
        }
    }

    fun raiseTopmost(window: Window) {
        val hwnd = getHwnd(window) ?: return
        guarded("overlay_raise", false) { setTopmost(hwnd, SWP_NOMOVE or SWP_NOSIZE or SWP_NOACTIVATE) }
    }
}
