package com.curtaintranslator.desktop

import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.ui.DesktopControlWindow
import javax.swing.SwingUtilities
import javax.swing.UIManager

fun main() {
    CrashReporter.install()
    System.setProperty("awt.useSystemAAFontSettings", "on")
    System.setProperty("swing.aatext", "true")

    SwingUtilities.invokeLater {
        runCatching {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName())
        }
        val controller = DesktopCurtainController()
        val window = DesktopControlWindow(controller)
        Runtime.getRuntime().addShutdownHook(
            Thread {
                runCatching { controller.close() }
            },
        )
        window.isVisible = true
    }
}
