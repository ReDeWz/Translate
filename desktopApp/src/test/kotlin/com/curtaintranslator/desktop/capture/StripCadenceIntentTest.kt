package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.awt.Rectangle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StripCadenceIntentTest {
    @Test fun idleCameraWakesWithinOneFastTickBeforePixelsChangeAndThenSlowsDown() = runTest {
        val camera = camera(hooksInstalled = true)
        camera.watch(withPatches = true)
        advanceTimeBy(1_200)
        runCurrent()
        val lastIdle = camera.starts.last()
        advanceTimeBy(1)
        camera.intent()
        camera.intent() // Two events at the same time must not be coalesced in metrics.
        val intentAt = currentTime
        advanceTimeBy(11)
        runCurrent()
        assertTrue(camera.starts.last() in intentAt..intentAt + 10)
        assertTrue(camera.starts.last() > lastIdle)

        advanceTimeBy(1_200)
        runCurrent()
        val fastGaps = camera.starts.filter { it in (intentAt + 10) until (intentAt + 995) }
            .zipWithNext { a, b -> b - a }
        assertTrue(fastGaps.size >= 95 && fastGaps.all { it == 10L }, fastGaps.toString())
        val slowGaps = camera.starts.filter { it >= intentAt + 1_000 }.zipWithNext { a, b -> b - a }
        assertTrue(slowGaps.isNotEmpty() && slowGaps.all { it == 80L }, slowGaps.toString())
        assertTrue("scrollIntent=2 " in camera.watcher.metrics())
        assertTrue("scrollIntent=0 " in camera.watcher.metrics())
    }

    @Test fun intentCannotStartCameraWithoutPatchesAndRearmsWithPatches() = runTest {
        val camera = camera(hooksInstalled = true)
        camera.watch(withPatches = false)
        camera.intent()
        advanceTimeBy(25)
        runCurrent()
        assertTrue(camera.starts.isEmpty())

        camera.watch(withPatches = true)
        runCurrent()
        assertEquals(listOf(25L), camera.starts)
        camera.watch(withPatches = false)
        camera.intent()
        advanceTimeBy(150)
        runCurrent()
        assertEquals(listOf(25L), camera.starts)
    }

    @Test fun hookInstallFailureKeepsTheOriginalSlowCadence() = runTest {
        val camera = camera(hooksInstalled = false)
        camera.watch(withPatches = true)
        advanceTimeBy(1_200)
        runCurrent()
        val samples = camera.starts.size
        camera.intent()
        advanceTimeBy(240)
        runCurrent()
        assertEquals(3, camera.starts.size - samples)
        assertEquals(listOf(80L, 80L, 80L), camera.starts.takeLast(4).zipWithNext { a, b -> b - a })
        assertTrue("scrollIntent=0 " in camera.watcher.metrics())
    }

    private fun TestScope.camera(hooksInstalled: Boolean): Camera {
        val nowNs = { currentTime * 1_000_000L }
        val signal = ScrollIntentSignal(nowNs).also { it.installed = hooksInstalled }
        val basis = ScriptedScreen.probe()
        val starts = mutableListOf<Long>()
        basis.frame.readStrips = { _, columns ->
            starts += currentTime
            columns.map { it.rows(basis.frame.image) }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + signal)
        return Camera(StripWatcher(scope, nowNs), signal, basis, starts)
    }

    private class Camera(
        val watcher: StripWatcher,
        private val signal: ScrollIntentSignal,
        private val basis: Probe,
        val starts: List<Long>,
    ) {
        fun intent() = signal.record()

        fun watch(withPatches: Boolean) = watcher.watch(
            basis, if (withPatches) listOf(Rectangle(5, 200, 20, 10)) else emptyList(),
        )
    }
}
