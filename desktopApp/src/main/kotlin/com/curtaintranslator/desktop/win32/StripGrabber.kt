package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.CapturedFrame
import com.curtaintranslator.desktop.capture.StripColumn
import com.curtaintranslator.desktop.capture.StripRows
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary

/** Synchronous on the strip worker: every batch owns its screen DC, compatible DC and DIB.
 * The full-frame and recording Robots never use these handles or this code path. */
internal object StripGrabber {
    private const val SRCCOPY_CAPTUREBLT = 0x40CC0020
    private val perMonitorAwareV2 = Pointer.createConstant(-4L)
    private val user by lazy { Native.load("user32", StripUser32::class.java) }
    private val gdi by lazy { Native.load("gdi32", StripGdi32::class.java) }

    fun read(frame: CapturedFrame, columns: List<StripColumn>): List<StripRows> {
        if (columns.isEmpty()) return emptyList()
        val height = frame.image.height
        val stride = columns.maxOf { it.width }
        val pixels = IntArray(stride * height)
        // GetDC/BitBlt must see physical desktop coordinates, including mixed-DPI displays.
        val previousDpi = checkNotNull(user.SetThreadDpiAwarenessContext(perMonitorAwareV2)) {
            "Strip SetThreadDpiAwarenessContext failed"
        }
        try {
            val screen = requireHandle(user.GetDC(null), "GetDC")
            try {
                val destination = requireHandle(gdi.CreateCompatibleDC(screen), "CreateCompatibleDC")
                try {
                    return withBitmap(screen, destination, stride, height) { bits ->
                        columns.map { column ->
                            val rect = column.physicalBounds(frame)
                            val start = System.nanoTime()
                            // Desktop composited pixels, including ordinary layered windows.
                            // WDA_EXCLUDEFROMCAPTURE still hides the curtain, as with Robot.
                            check(gdi.BitBlt(destination, 0, 0, rect.width, rect.height, screen, rect.x, rect.y,
                                SRCCOPY_CAPTUREBLT)) { "Strip BitBlt failed" }
                            check(gdi.GdiFlush()) { "Strip GdiFlush failed" }
                            val end = System.nanoTime()
                            bits.read(0, pixels, 0, pixels.size)
                            column.rows(pixels, stride, height).during(start, end)
                        }
                    }
                } finally {
                    gdi.DeleteDC(destination)
                }
            } finally {
                user.ReleaseDC(null, screen)
            }
        } finally {
            user.SetThreadDpiAwarenessContext(previousDpi)
        }
    }

    private fun <T> withBitmap(screen: Pointer, destination: Pointer, width: Int, height: Int, read: (Pointer) -> T): T {
        val bits = PointerByReference()
        val bitmap = Memory(40).use { info ->
            // BITMAPINFOHEADER: 32-bit BI_RGB (BGRX), top-down, no palette.
            info.clear()
            info.setInt(0, 40)
            info.setInt(4, width)
            info.setInt(8, -height)
            info.setShort(12, 1)
            info.setShort(14, 32)
            requireHandle(gdi.CreateDIBSection(screen, info, 0, bits, null, 0), "CreateDIBSection")
        }
        try {
            val previous = requireHandle(gdi.SelectObject(destination, bitmap), "SelectObject")
            try {
                return read(requireHandle(bits.value, "DIB pixels"))
            } finally {
                gdi.SelectObject(destination, previous)
            }
        } finally {
            gdi.DeleteObject(bitmap)
        }
    }

    private fun requireHandle(handle: Pointer?, operation: String): Pointer =
        checkNotNull(handle?.takeUnless { Pointer.nativeValue(it) == -1L }) { "Strip $operation failed" }

    interface StripUser32 : StdCallLibrary {
        fun SetThreadDpiAwarenessContext(context: Pointer): Pointer?
        fun GetDC(window: Pointer?): Pointer?
        fun ReleaseDC(window: Pointer?, dc: Pointer): Int
    }

    interface StripGdi32 : StdCallLibrary {
        fun CreateCompatibleDC(dc: Pointer): Pointer?
        fun DeleteDC(dc: Pointer): Boolean
        fun CreateDIBSection(dc: Pointer, info: Pointer, usage: Int, bits: PointerByReference,
                             section: Pointer?, offset: Int): Pointer?
        fun SelectObject(dc: Pointer, objectHandle: Pointer): Pointer?
        fun DeleteObject(objectHandle: Pointer): Boolean
        fun BitBlt(destination: Pointer, x: Int, y: Int, width: Int, height: Int,
                   source: Pointer, sourceX: Int, sourceY: Int, operation: Int): Boolean
        fun GdiFlush(): Boolean
    }
}
