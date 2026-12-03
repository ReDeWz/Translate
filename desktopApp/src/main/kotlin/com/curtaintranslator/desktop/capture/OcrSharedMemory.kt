package com.curtaintranslator.desktop.capture

import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import java.awt.image.BufferedImage
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID

internal class OcrFrameLayout(width: Int, height: Int) {
    init {
        require(width > 0 && height > 0 && width.toLong() * height <= 134217728 / 4) {
            "Frame is too large for Windows OCR"
        }
    }

    val count = width * height * 4
    private val dimensions = "$count:$width:$height:${width * 4}"

    fun mappedHeader(scale: Double, name: String) = "FRAME4:$dimensions:$scale:$name:0"
    fun pipeHeader(scale: Double?) = "FRAME:$dimensions:BGRA8" + (scale?.let { ":$it" } ?: "")
}

internal class OcrMappedView(val name: String, val buffer: ByteBuffer, private val release: () -> Unit) : Closeable {
    override fun close() = release()
}

internal fun createOcrMapping(size: Int, kernel: Kernel32 = Kernel32.INSTANCE,
                               lastError: () -> Int = Native::getLastError): OcrMappedView {
    val name = "Local\\CurtainOcr-${UUID.randomUUID()}"
    val handle = kernel.CreateFileMapping(WinBase.INVALID_HANDLE_VALUE, null, WinNT.PAGE_READWRITE, 0, size, name)
        ?: throw IOException("Cannot create OCR mapping")
    try {
        // JNA preserves the error of CreateFileMapping itself; a separate GetLastError call can
        // observe a stale value and would disable the mapping for the helper's lifetime.
        if (lastError() == WinError.ERROR_ALREADY_EXISTS) throw IOException("OCR mapping already exists")
        val view = kernel.MapViewOfFile(handle, WinBase.FILE_MAP_WRITE, 0, 0, size)
            ?: throw IOException("Cannot map OCR frame")
        try {
            return OcrMappedView(name, view.getByteBuffer(0L, size.toLong())) {
                try { kernel.UnmapViewOfFile(view) } finally { kernel.CloseHandle(handle) }
            }
        } catch (e: Throwable) {
            kernel.UnmapViewOfFile(view)
            throw e
        }
    } catch (e: Throwable) {
        kernel.CloseHandle(handle)
        throw e
    }
}

/** Per helper. Retirement can race a pack but never unmaps memory underneath a bulk copy. */
internal class OcrSharedMemory(private val create: (Int) -> OcrMappedView) : Closeable {
    private var current: OcrMappedView? = null
    private var disabled = false

    @Synchronized
    fun pack(frame: BufferedImage, layout: OcrFrameLayout, packer: OcrFrameBuffer, scale: Double): String? {
        if (disabled) return null
        var view = current
        if (view == null || view.buffer.capacity() < layout.count) {
            view?.close()
            current = null
            view = try {
                create(layout.count)
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            } catch (_: LinkageError) {
                null
            }
            if (view == null) {
                disabled = true
                return null
            }
            current = view
        }
        packer.pack(frame, view.buffer)
        return layout.mappedHeader(scale, view.name)
    }

    @Synchronized
    override fun close() {
        disabled = true
        current?.close()
        current = null
    }
}
