package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.telemetry.LogLevel
import com.curtaintranslator.desktop.telemetry.Telemetry
import com.curtaintranslator.desktop.telemetry.TelemetryTuning
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.ZoneId
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.WindowConstants
import javax.swing.text.DefaultCaret

/** Body of the debug panel: a log level selector over the rows as monospaced text. EDT only. */
internal class DebugPanelContent(private val setLevel: (LogLevel) -> Unit) : JPanel(BorderLayout()) {
    val levelSelector = JComboBox(LogLevel.entries.toTypedArray())
    val area = JTextArea()

    /** True while [render] moves the selector to the current level, which is not the user's choice. */
    private var following = false
    private var shownText = ""

    init {
        background = bgMain
        preferredSize = Dimension(580, 660)
        levelSelector.selectedIndex = -1
        levelSelector.addActionListener {
            val level = levelSelector.selectedItem as? LogLevel
            if (!following && level != null) setLevel(level)
        }
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 6)).apply {
            isOpaque = false
            add(JLabel("Nivel del registro").apply {
                foreground = textMuted
                font = uiFont(12)
            })
            add(levelSelector)
        }
        area.isEditable = false
        area.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        area.background = bgMain
        area.foreground = textPrimary
        area.border = BorderFactory.createEmptyBorder(4, 8, 8, 8)
        // A refresh replaces the text: keep the scroll position instead of jumping to the caret.
        (area.caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        add(bar, BorderLayout.NORTH)
        add(JScrollPane(area).apply { border = BorderFactory.createEmptyBorder() }, BorderLayout.CENTER)
    }

    /** Shows [view]; the selector follows the current level (unless its list is open) without calling setLevel. */
    fun render(view: DebugView) {
        val level = view.level
        if (level != null && !levelSelector.isPopupVisible && levelSelector.selectedItem != level) {
            following = true
            try {
                levelSelector.selectedItem = level
            } finally {
                following = false
            }
        }
        if (view.text != shownText) {
            shownText = view.text
            area.text = view.text
        }
    }
}

/**
 * Small always-on-top window with live numbers from [DebugSources] ([DebugPanelModel] formats them); opened and
 * closed with Alt+Shift+D through [toggle]. Its window is excluded from screen capture, so the OCR never reads it.
 *
 * Threading: every method is EDT only. While visible, a Swing timer asks for a refresh every
 * [TelemetryTuning.DEBUG_PANEL_REFRESH_MS]; the sources are read on [reader] (by default one daemon thread,
 * [TelemetryTuning.DEBUG_PANEL_THREAD], that ends after [TelemetryTuning.DEBUG_PANEL_IDLE_MS] idle), at most one
 * read at a time ([reading]), and the rows are rendered back on the EDT. Hidden, it does no work at all.
 */
internal class DebugPanelWindow(
    private val sources: DebugSources = DebugSources(),
    private val reader: Executor = newReader(),
    private val excludeFromCapture: (Window) -> Boolean = Win32OverlayBridge::excludeFromCapture,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    val content = DebugPanelContent(sources.setLevel)

    /** EDT. Created on the first [show], dropped by [close]. */
    private var frame: JFrame? = null

    /** Set on the EDT when a read starts, cleared on the EDT when its rows are rendered. */
    private val reading = AtomicBoolean()

    /** Reader thread only: a failing source is logged once, not 4 times a second. */
    @Volatile
    private var failureLogged = false

    private val timer = Timer(TelemetryTuning.DEBUG_PANEL_REFRESH_MS) { refresh() }.apply {
        initialDelay = 0
        isCoalesce = true
    }

    val isVisible: Boolean get() = frame?.isVisible == true

    /** True while the refresh timer runs, i.e. while the panel is visible. */
    val refreshing: Boolean get() = timer.isRunning

    fun toggle() = if (isVisible) hide() else show()

    fun show() {
        val window = frame ?: createFrame().also { frame = it }
        if (!window.isVisible) window.isVisible = true
        timer.start()
        refresh()
    }

    fun hide() {
        timer.stop()
        frame?.isVisible = false
    }

    /** Hides and disposes the window; [show] opens a new one. The default reader thread ends on its own when idle. */
    fun close() {
        timer.stop()
        frame?.dispose()
        frame = null
    }

    /** Starts one read of the sources unless the panel is hidden or a read is still in flight. */
    fun refresh() {
        if (!isVisible || !reading.compareAndSet(false, true)) return
        try {
            reader.execute(::readAndPost)
        } catch (_: RejectedExecutionException) {
            reading.set(false)
        }
    }

    /**
     * Reader thread: everything but painting happens here, so the EDT never waits on a source's lock. The next
     * read is allowed once the EDT got this one, even when an `Error` escapes to the thread's crash handler.
     */
    private fun readAndPost() {
        var view: DebugView? = null
        try {
            view = try {
                DebugPanelModel.view(DebugPanelModel.read(sources), zone)
            } catch (e: Exception) {
                if (!failureLogged) {
                    failureLogged = true
                    Telemetry.error("debug_panel", e)
                }
                DebugPanelModel.failure(e)
            }
        } finally {
            val read = view
            SwingUtilities.invokeLater {
                reading.set(false)
                if (read != null && isVisible) content.render(read)
            }
        }
    }

    private fun createFrame(): JFrame = JFrame("Depuración · Curtain Translator").apply {
        defaultCloseOperation = WindowConstants.HIDE_ON_CLOSE
        type = Window.Type.UTILITY
        isAlwaysOnTop = true
        // Alt+Shift+D must not take the focus from the document being read.
        isAutoRequestFocus = false
        contentPane = content
        addComponentListener(object : ComponentAdapter() {
            override fun componentHidden(e: ComponentEvent) = timer.stop()
        })
        pack()
        // Displayable after pack(): exclude it before it is ever shown. If Windows refuses, the OCR can read it.
        val excluded = excludeFromCapture(this)
        Telemetry.log(if (excluded) LogLevel.INFO else LogLevel.WARN, "event=debug_panel captureExcluded=$excluded")
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        setLocation(screen.x + screen.width - width - MARGIN, screen.y + MARGIN)
    }

    /** The default reader: one daemon thread, created on demand and ended when idle. */
    private class OwnReader : ThreadPoolExecutor(
        0, 1, TelemetryTuning.DEBUG_PANEL_IDLE_MS, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
        CrashReporter.threadFactory(TelemetryTuning.DEBUG_PANEL_THREAD, daemon = true),
    )

    private companion object {
        const val MARGIN = 16

        fun newReader(): Executor = OwnReader()
    }
}
