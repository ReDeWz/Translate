package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.ReadingLogCapture
import com.curtaintranslator.desktop.telemetry.LogLevel
import com.curtaintranslator.desktop.telemetry.TelemetrySnapshot
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import org.junit.Assume.assumeFalse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DebugPanelWindowTest {
    private val levelsSet = CopyOnWriteArrayList<LogLevel>()
    private val reads = AtomicInteger()

    private val sources = DebugSources(
        telemetry = {
            reads.incrementAndGet()
            TelemetrySnapshot("t8", LogLevel.INFO, 0, 0, false, emptyList(), emptyMap())
        },
        recentErrors = { emptyList() },
        writerAlive = { true },
        setLevel = { levelsSet += it },
        busy = { emptyList() },
    )

    private fun view(level: LogLevel?) = DebugView(level, emptyList(), "texto $level")

    private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    @Test
    fun theLevelSelectorCallsSetLevelOnlyWhenTheUserPicksALevel() = onEdt {
        val content = DebugPanelContent(sources.setLevel)

        content.render(view(LogLevel.INFO))
        assertEquals(LogLevel.INFO, content.levelSelector.selectedItem)
        assertEquals("texto INFO", content.area.text)
        assertTrue(levelsSet.isEmpty(), "following the current level is not a choice: $levelsSet")

        content.levelSelector.selectedItem = LogLevel.DEBUG
        assertEquals(listOf(LogLevel.DEBUG), levelsSet)

        content.render(view(LogLevel.DEBUG))
        content.render(view(null))
        assertEquals(LogLevel.DEBUG, content.levelSelector.selectedItem)
        assertEquals(listOf(LogLevel.DEBUG), levelsSet)
    }

    @Test
    fun itReadsTheSourcesOnlyWhileVisible() {
        assumeFalse("Needs a desktop session", GraphicsEnvironment.isHeadless())
        val excluded = CopyOnWriteArrayList<Window>()
        val panel = DebugPanelWindow(sources, reader = Executor { it.run() }, excludeFromCapture = { excluded += it; true })
        try {
            onEdt {
                panel.refresh()
                assertFalse(panel.isVisible)
                assertFalse(panel.refreshing)
            }
            assertEquals(0, reads.get(), "a panel never shown read its sources")

            onEdt { panel.toggle() }
            onEdt { }
            onEdt {
                assertTrue(panel.isVisible)
                assertTrue(panel.refreshing)
                assertTrue(reads.get() >= 1)
                assertTrue(panel.content.area.text.startsWith("── Registro ──\nSesión"), panel.content.area.text)
                assertEquals(1, excluded.size)
                panel.hide()
                assertFalse(panel.refreshing)
            }
            val hidden = reads.get()
            onEdt { panel.refresh() }
            onEdt { }
            assertEquals(hidden, reads.get(), "a hidden panel read its sources")

            onEdt { panel.toggle() }
            onEdt {
                assertTrue(panel.isVisible)
                assertEquals(1, excluded.size, "the same window is excluded from capture once")
                panel.close()
                assertFalse(panel.isVisible)
                assertFalse(panel.refreshing)
            }
        } finally {
            onEdt { panel.close() }
        }
    }

    @Test
    fun aClosedPanelRefreshesAgainWhenItIsShownAgain() {
        assumeFalse("Needs a desktop session", GraphicsEnvironment.isHeadless())
        val panel = DebugPanelWindow(sources, excludeFromCapture = { true })
        fun awaitReadsAbove(count: Int) {
            val end = System.nanoTime() + 5_000_000_000L
            while (reads.get() <= count) {
                check(System.nanoTime() < end) { "the panel's reader never read the sources" }
                Thread.sleep(10)
            }
        }
        try {
            onEdt { panel.show() }
            awaitReadsAbove(0)
            onEdt { panel.close() }
            val closed = reads.get()
            onEdt { panel.show() }
            awaitReadsAbove(closed)
        } finally {
            onEdt { panel.close() }
        }
    }

    @Test
    fun atMostOneReadIsInFlight() {
        assumeFalse("Needs a desktop session", GraphicsEnvironment.isHeadless())
        val queued = CopyOnWriteArrayList<Runnable>()
        val panel = DebugPanelWindow(sources, reader = Executor { queued += it }, excludeFromCapture = { true })
        try {
            onEdt {
                panel.show()
                repeat(3) { panel.refresh() }
                assertEquals(1, queued.size)
            }
            queued.removeAt(0).run()
            onEdt { } // the rows are rendered and the next read may start
            onEdt {
                assertTrue(panel.content.area.text.startsWith("── Registro ──"), panel.content.area.text)
                panel.refresh()
                assertEquals(1, queued.size)
            }
            assertSame(queued.first(), queued.single())
        } finally {
            onEdt { panel.close() }
        }
    }


    @Test
    fun aPanelWindowsCouldNotExcludeFromCaptureIsLogged() {
        assumeFalse("Needs a desktop session", GraphicsEnvironment.isHeadless())
        ReadingLogCapture().use { log ->
            val panel = DebugPanelWindow(sources, reader = Executor { it.run() }, excludeFromCapture = { false })
            try {
                onEdt { panel.toggle() }
                log.await { it == "event=debug_panel captureExcluded=false" }
            } finally {
                onEdt { panel.close() }
            }
        }
    }
}
