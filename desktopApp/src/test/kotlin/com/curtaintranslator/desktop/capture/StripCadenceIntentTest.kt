package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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

    @Test fun intentWakesTheIdleCameraInTheSameSchedulingStep() = runTest {
        val camera = camera(hooksInstalled = true)
        camera.watch(withPatches = true)
        advanceTimeBy(1_200)
        runCurrent()
        val lastIdle = camera.starts.last()
        advanceTimeBy(3) // Off any 10 ms polling tick of the idle camera.
        assertEquals(3L, (currentTime - lastIdle) % 10)
        val intentAt = currentTime
        camera.intent()
        runCurrent()
        assertEquals(intentAt, camera.starts.last(), "The hook must wake the camera, not wait for a poll")
        advanceTimeBy(25)
        runCurrent()
        assertEquals(listOf(10L, 10L), camera.starts.takeLast(3).zipWithNext { a, b -> b - a })
    }

    @Test fun batchSlowerThanTheFastIntervalStartsTheNextOneAtOnce() = runTest {
        // Live strip batches take 16-19 ms; a further delay(1) costs a whole ~15.6 ms timer tick.
        assertEquals(setOf(12L), fastCadence(readMs = 12))
    }

    @Test fun lastMillisecondOfTheFastIntervalIsNotSleptOnTheTimer() = runTest {
        assertEquals(setOf(9L), fastCadence(readMs = 9))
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

    /** Start-to-start gaps of a camera whose strips keep changing and whose reads take [readMs]. */
    private fun TestScope.fastCadence(readMs: Long): Set<Long> {
        val starts = mutableListOf<Long>()
        val basis = ScriptedScreen.probe()
        basis.frame.readStrips = { _, columns ->
            starts += currentTime
            delay(readMs)
            val image = ScriptedScreen.probe(scroll = if (starts.size % 2 == 0) 27 else 0).frame.image
            columns.map { it.rows(image) }
        }
        StripWatcher(backgroundScope) { currentTime * 1_000_000L }.watch(basis, listOf(Rectangle(5, 200, 20, 10)))
        advanceTimeBy(600)
        runCurrent()
        assertTrue(starts.size > 40, starts.toString())
        return starts.zipWithNext { a, b -> b - a }.toSet()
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
