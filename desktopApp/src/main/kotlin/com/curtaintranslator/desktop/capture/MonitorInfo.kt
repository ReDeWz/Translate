package com.curtaintranslator.desktop.capture

import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.Rectangle

data class MonitorInfo(
    val index: Int,
    val id: String,
    val label: String,
    val logicalBounds: Rectangle,
    val scaleX: Double,
    val scaleY: Double,
    val isPrimary: Boolean,
    val device: GraphicsDevice,
) {
    val logicalWidth: Int get() = logicalBounds.width
    val logicalHeight: Int get() = logicalBounds.height

    override fun toString(): String = label
}

object MonitorEnumerator {

    fun listMonitors(): List<MonitorInfo> {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val defaultDevice = env.defaultScreenDevice
        val devices = env.screenDevices
        return devices.mapIndexed { idx, device ->
            val cfg = device.defaultConfiguration
            val bounds = cfg.bounds
            val transform = cfg.defaultTransform
            val isPrimary = device == defaultDevice || (bounds.x == 0 && bounds.y == 0)
            val positionHint = when {
                isPrimary -> "Principal"
                bounds.x < 0 -> "Izquierda"
                bounds.x > 0 -> "Derecha"
                else -> "Secundario"
            }
            val label = "Monitor ${idx + 1} (${bounds.width}×${bounds.height} · $positionHint)"
            MonitorInfo(
                index = idx,
                id = device.iDstring,
                label = label,
                logicalBounds = Rectangle(bounds),
                scaleX = transform.scaleX.coerceAtLeast(1.0),
                scaleY = transform.scaleY.coerceAtLeast(1.0),
                isPrimary = isPrimary,
                device = device,
            )
        }
    }
}
