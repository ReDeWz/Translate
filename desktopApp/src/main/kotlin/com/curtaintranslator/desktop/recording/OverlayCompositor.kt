package com.curtaintranslator.desktop.recording

import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.floor

internal sealed interface RecordingComposition {
    data class Ready(val image: BufferedImage) : RecordingComposition
    data object Stale : RecordingComposition
    data object Unavailable : RecordingComposition
}

/** A layer is rendered in its own ARGB surface because the Swing painters clear their background. */
internal class OverlayCompositor(
    private val monitorBounds: Rectangle,
    private val width: Int,
    private val height: Int,
) {
    private val scaleX = width.toDouble() / monitorBounds.width
    private val scaleY = height.toDouble() / monitorBounds.height

    class Layer(val image: BufferedImage, val x: Int, val y: Int)

    fun renderLayer(windowBounds: Rectangle, renderTo: (Graphics2D) -> Unit): Layer? {
        val x = (windowBounds.x - monitorBounds.x) * scaleX
        val y = (windowBounds.y - monitorBounds.y) * scaleY
        val left = floor(x).toInt().coerceAtLeast(0)
        val top = floor(y).toInt().coerceAtLeast(0)
        val right = ceil(x + windowBounds.width * scaleX).toInt().coerceAtMost(width)
        val bottom = ceil(y + windowBounds.height * scaleY).toInt().coerceAtMost(height)
        if (right <= left || bottom <= top) return null

        val image = BufferedImage(right - left, bottom - top, BufferedImage.TYPE_INT_ARGB_PRE)
        val g = image.createGraphics()
        try {
            // Retain the subpixel origin of a window on a fractional-DPI monitor.
            g.translate(x - left, y - top)
            g.scale(scaleX, scaleY)
            g.clipRect(0, 0, windowBounds.width, windowBounds.height)
            renderTo(g)
        } finally {
            g.dispose()
        }
        return Layer(image, left, top)
    }

    /** Called by the sampler; no Swing window is repainted or observed as a live paint. */
    fun composeOnEdt(
        capture: BufferedImage,
        eligible: () -> Boolean,
        fresh: () -> Boolean,
        render: OverlayCompositor.() -> List<Layer>?,
    ): RecordingComposition {
        var stale = false
        var layers: List<Layer>? = null
        SwingUtilities.invokeAndWait {
            if (!eligible()) return@invokeAndWait
            if (!fresh()) {
                stale = true
                return@invokeAndWait
            }
            val snapshot = render() ?: return@invokeAndWait
            if (!eligible()) return@invokeAndWait
            // The producer can publish a probe while Swing is rasterizing the snapshot.
            if (!fresh()) stale = true
            else layers = snapshot
        }
        if (stale) return RecordingComposition.Stale
        val snapshot = layers ?: return RecordingComposition.Unavailable
        return RecordingComposition.Ready(compose(capture, snapshot))
    }

    /** The caller owns the RGB capture; draw into it without a second monitor-sized RGB allocation. */
    fun compose(capture: BufferedImage, layers: List<Layer>): BufferedImage {
        val g = capture.createGraphics()
        try {
            layers.forEach { g.drawImage(it.image, it.x, it.y, null) }
        } finally {
            g.dispose()
        }
        return capture
    }
}
