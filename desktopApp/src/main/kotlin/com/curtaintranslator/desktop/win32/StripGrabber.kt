package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.CapturedFrame
import com.curtaintranslator.desktop.capture.StripColumn
import com.curtaintranslator.desktop.capture.StripRows
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Rectangle
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Separate from both Robots. The worker acquires, uses and releases the screen DCs. */
internal object StripGrabber {
    private const val SRCCOPY = 0x00CC0020
    private const val CAPTUREBLT = 0x40000000
    private const val LANES = 3
    private const val MAX_MONITORS = 8
    // Keep legacy layered-window behavior until a live desktop verifies SRCCOPY alone.
    private val defaultCaptureBlt = System.getProperty("curtain.strips.captureBlt", "true").toBoolean()
    private val perMonitorAwareV2 = Pointer.createConstant(-4L)
    private val user by lazy { Native.load("user32", StripUser32::class.java) }
    private val gdi by lazy { Native.load("gdi32", StripGdi32::class.java) }
    private val screens = LinkedHashMap<String, Surface>(MAX_MONITORS, 0.75f, true)
    private var physicalDpi = false // Accessed only by the GDI worker.
    private val worker by lazy {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "curtain-strip-gdi").apply { isDaemon = true }
        }
        Runtime.getRuntime().addShutdownHook(Thread({
            executor.execute { screens.values.forEach(Surface::close); screens.clear() }
            executor.shutdown()
            executor.awaitTermination(500, TimeUnit.MILLISECONDS)
        }, "curtain-strip-gdi-cleanup"))
        executor
    }

    fun read(
        frame: CapturedFrame, columns: List<StripColumn>, captureBlt: Boolean = defaultCaptureBlt,
        copyRgb: ((IntArray) -> Unit)? = null,
    ): List<StripRows> {
        if (columns.isEmpty()) return emptyList()
        require(columns.size <= LANES)
        return onWorker {
            val surface = surfaceFor(frame, columns.maxOf { it.width })
            try {
                val op = if (captureBlt) SRCCOPY or CAPTUREBLT else SRCCOPY
                // Put each strip in its own adjacent lane, then synchronize only once
                // before accessing the DIB. The shared end time bounds all exposures.
                for (i in columns.indices) surface.blit(frame, columns[i], i, op)
                val end = flush()
                List(columns.size) { i ->
                    val column = columns[i]
                    val left = i * surface.laneWidth
                    if (copyRgb != null) copyRgb(surface.copyRgb(column.width, left) { surface.pixels.get(it) })
                    // Only the immutable results escape. Never reuse hash arrays that the
                    // coordinator or the actor can still compare after the next batch.
                    column.rows(surface.pixels, surface.stride, surface.height, left, surface.starts[i], end)
                }
            } catch (e: RuntimeException) {
                screens.remove(frame.monitor.id)?.close()
                throw e
            }
        }
    }

    /** Desktop benchmark baseline: transient DC/DIB, individual flushes, and a pixel copy. */
    fun readLegacy(
        frame: CapturedFrame, columns: List<StripColumn>, copyRgb: ((IntArray) -> Unit)? = null,
    ): List<StripRows> {
        if (columns.isEmpty()) return emptyList()
        return onWorker {
            newSurface(frame, columns.maxOf { it.width }, 1).use { surface ->
                val pixels = IntArray(surface.stride * surface.height)
                columns.map { column ->
                    surface.blit(frame, column, 0, SRCCOPY or CAPTUREBLT)
                    val end = flush()
                    surface.bits.read(0, pixels, 0, pixels.size)
                    if (copyRgb != null) copyRgb(surface.copyRgb(column.width, 0) { pixels[it] })
                    column.rows(pixels, surface.stride, surface.height).during(surface.starts[0], end)
                }
            }
        }
    }

    private fun <T> onWorker(read: () -> T): T = try {
        worker.submit<T> {
            // Both GetDC and BitBlt must see physical coordinates on mixed-DPI desktops.
            if (!physicalDpi) {
                requireHandle(user.SetThreadDpiAwarenessContext(perMonitorAwareV2), "SetThreadDpiAwarenessContext")
                physicalDpi = true
            }
            read()
        }.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun surfaceFor(frame: CapturedFrame, laneWidth: Int): Surface {
        val id = frame.monitor.id
        screens[id]?.let { if (it.matches(frame, laneWidth)) return it }
        screens.remove(id)?.close()
        if (screens.size == MAX_MONITORS) {
            val oldest = screens.entries.iterator()
            val surface = oldest.next().value
            oldest.remove()
            surface.close()
        }
        return newSurface(frame, laneWidth, LANES).also { screens[id] = it }
    }

    private fun flush(): Long {
        check(gdi.GdiFlush()) { "Strip GdiFlush failed" }
        return System.nanoTime()
    }

    private fun newSurface(frame: CapturedFrame, laneWidth: Int, lanes: Int): Surface {
        val screen = requireHandle(user.GetDC(null), "GetDC")
        var destination: Pointer? = null
        var bitmap: Pointer? = null
        var previous: Pointer? = null
        try {
            destination = requireHandle(gdi.CreateCompatibleDC(screen), "CreateCompatibleDC")
            val bits = PointerByReference()
            bitmap = Memory(40).use { info ->
                // BITMAPINFOHEADER: 32-bit BI_RGB (BGRX), top-down, no palette.
                info.clear()
                info.setInt(0, 40)
                info.setInt(4, laneWidth * lanes)
                info.setInt(8, -frame.image.height)
                info.setShort(12, 1)
                info.setShort(14, 32)
                requireHandle(gdi.CreateDIBSection(screen, info, 0, bits, null, 0), "CreateDIBSection")
            }
            previous = requireHandle(gdi.SelectObject(destination, bitmap), "SelectObject")
            return Surface(frame, laneWidth, lanes, screen, destination, bitmap, previous, requireHandle(bits.value, "DIB pixels"))
        } catch (t: Throwable) {
            release(screen, destination, bitmap, previous)
            throw t
        }
    }

    private fun release(screen: Pointer, destination: Pointer?, bitmap: Pointer?, previous: Pointer?) {
        if (destination != null && previous != null) gdi.SelectObject(destination, previous)
        if (bitmap != null) gdi.DeleteObject(bitmap)
        if (destination != null) gdi.DeleteDC(destination)
        user.ReleaseDC(null, screen)
    }

    private class Surface(
        frame: CapturedFrame, val laneWidth: Int, lanes: Int,
        private val screen: Pointer, private val destination: Pointer, private val bitmap: Pointer,
        private val previous: Pointer, val bits: Pointer,
    ) : AutoCloseable {
        private val bounds = Rectangle(frame.monitor.logicalBounds)
        private val scaleX = frame.monitor.scaleX
        private val scaleY = frame.monitor.scaleY
        private val width = frame.image.width
        val height = frame.image.height
        val stride = laneWidth * lanes
        val starts = LongArray(lanes)
        // A reusable view, not Pointer.getInt's JNI round trip for every pixel.
        val pixels = bits.getByteBuffer(0, 4L * stride * height).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()

        fun matches(frame: CapturedFrame, lane: Int) = lane <= laneWidth &&
            width == frame.image.width && height == frame.image.height && bounds == frame.monitor.logicalBounds &&
            scaleX == frame.monitor.scaleX && scaleY == frame.monitor.scaleY

        fun blit(frame: CapturedFrame, column: StripColumn, lane: Int, operation: Int) {
            starts[lane] = System.nanoTime()
            if (!gdi.BitBlt(destination, lane * laneWidth, 0, column.width, height, screen,
                    column.physicalX(frame), bounds.y, operation)) {
                // The thrown message is never logged; the code goes to the Win32 error log.
                throw IllegalStateException("Strip BitBlt failed (Win32 ${Win32Errors.failed("BitBlt")})")
            }
        }

        inline fun copyRgb(width: Int, left: Int, pixel: (Int) -> Int): IntArray = IntArray(width * height) { p ->
            pixel((p / width) * stride + left + p % width) and 0xffffff
        }

        override fun close() = release(screen, destination, bitmap, previous)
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
