package com.curtaintranslator.desktop

import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.telemetry.StallWatchdog
import com.curtaintranslator.desktop.telemetry.Telemetry
import com.curtaintranslator.desktop.ui.ControlTuning
import com.curtaintranslator.desktop.ui.DesktopControlWindow
import com.curtaintranslator.desktop.util.ReadingLog
import javax.swing.SwingUtilities
import javax.swing.UIManager

fun main() {
    CrashReporter.install()
    // EDT stalls over 100 ms, a stuck OCR request or coordinator step, and a dead log writer (S1).
    StallWatchdog.start()
    System.setProperty("awt.useSystemAAFontSettings", "on")
    System.setProperty("swing.aatext", "true")

    SwingUtilities.invokeLater {
        runCatching {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName())
        }
        val controller = DesktopCurtainController()
        val window = DesktopControlWindow(controller)
        val hook = shutdownHook({
            try {
                controller.close()
            } finally {
                StallWatchdog.close()
            }
        })
        Runtime.getRuntime().addShutdownHook(hook)
        // The log's own shutdown hook waits for this one, so the lines logged while closing are written.
        Telemetry.closeAfter(hook)
        window.isVisible = true
        // Launched after the window is shown and run off the EDT: the panel appears without waiting for them.
        controller.startWarmUps()
    }
}

/**
 * The JVM shutdown hook (not started). It closes the controller first, so the controller's last lines are
 * queued, then flushes the session log with a bounded wait ([Telemetry.flush], 1 s by default) so they are
 * written before the JVM exits. A failing close is logged and the flush still runs.
 */
internal fun shutdownHook(close: () -> Unit, flush: () -> Unit = { Telemetry.flush() }): Thread =
    CrashReporter.threadFactory(ControlTuning.SHUTDOWN_HOOK_THREAD, daemon = false).newThread {
        try {
            close()
        } catch (e: Exception) {
            ReadingLog.error("shutdown", e)
        } finally {
            flush()
        }
    }
