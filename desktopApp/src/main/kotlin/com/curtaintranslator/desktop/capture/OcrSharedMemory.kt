package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.ReadingLog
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

/** A shared-memory call failed with the Windows error [winError] of that call. */
internal class OcrMappingException(val winError: Int, message: String) : IOException(message)

internal class OcrMappedView(val name: String, val buffer: ByteBuffer, private val release: () -> Unit) : Closeable {
    override fun close() = release()
}

internal fun createOcrMapping(size: Int, kernel: Kernel32 = Kernel32.INSTANCE,
                               lastError: () -> Int = Native::getLastError): OcrMappedView {
    val name = "Local\\CurtainOcr-${UUID.randomUUID()}"
    // JNA preserves the error of each call itself; a separate GetLastError call can observe a stale value
    // (and a stale ERROR_ALREADY_EXISTS would disable the mapping for the helper's lifetime).
    val handle = kernel.CreateFileMapping(WinBase.INVALID_HANDLE_VALUE, null, WinNT.PAGE_READWRITE, 0, size, name)
        ?: throw OcrMappingException(lastError(), "Cannot create OCR mapping")
    try {
        if (lastError() == WinError.ERROR_ALREADY_EXISTS) {
            throw OcrMappingException(WinError.ERROR_ALREADY_EXISTS, "OCR mapping already exists")
        }
        val view = kernel.MapViewOfFile(handle, WinBase.FILE_MAP_WRITE, 0, 0, size)
            ?: throw OcrMappingException(lastError(), "Cannot map OCR frame")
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

/**
 * Per helper. Retirement can race a pack but never unmaps memory underneath a bulk copy. A mapping that
 * cannot be created disables shared memory for this helper and is logged once with its Windows error.
 */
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
            var winError = "unknown"
            view = try {
                create(layout.count)
            } catch (e: IOException) {
                if (e is OcrMappingException) winError = e.winError.toString()
                null
            } catch (_: RuntimeException) {
                null
            } catch (_: LinkageError) {
                null
            }
            if (view == null) {
                disabled = true
                ReadingLog.event("event=ocr_map_unavailable side=client winError=$winError fallback=pipe")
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
