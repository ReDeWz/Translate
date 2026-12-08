package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.telemetry.StallWatchdog
import com.curtaintranslator.desktop.telemetry.TelemetryTuning
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

/** Each step of the coordinator's actor holds a watchdog token, so a stuck step is reported as a stall. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorWatchdogTest {
    private val s = ScriptedScreen

    @Test fun actorStepsHoldTheCoordinatorTokenOnlyWhileTheyRun() = runTest {
        val openDuringShow = mutableListOf<List<String>>()
        StallWatchdog.start()
        try {
            val r = ScanCoordinator(backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
                TranslationQueue(backgroundScope),provider { error("local translations only") },
                recognize = { Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1) },
                prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
                view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },
                show = { openDuringShow += StallWatchdog.openComponents().map { it.component } },
                nowNs = { testScheduler.currentTime * 1_000_000 })
            r.offer(Probe(s.probe().frame,0)); runCurrent()
            assertTrue(openDuringShow.isNotEmpty())
            // Tracking and scan results display from inside an actor step.
            assertTrue(openDuringShow.any { TelemetryTuning.COMPONENT_COORDINATOR in it },"$openDuringShow")
            // Showing runs inside the tracking step: the nested step is the same busy component, listed once.
            assertTrue(openDuringShow.all { open -> open.count { it == TelemetryTuning.COMPONENT_COORDINATOR } <= 1 },
                "$openDuringShow")
            assertTrue(StallWatchdog.openComponents().none { it.component == TelemetryTuning.COMPONENT_COORDINATOR },
                "a finished step must close its token")
        } finally { StallWatchdog.close() }
    }

    /** One display stuck past the coordinator's limit is one stall line, though it runs in two nested steps. */
    @Test fun oneStuckDisplayIsOneCoordinatorStall() = runTest {
        ReadingLogCapture().use { log ->
            StallWatchdog.start()
            try {
                var first = true
                val r = ScanCoordinator(backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
                    TranslationQueue(backgroundScope),provider { error("local translations only") },
                    recognize = { Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1) },
                    prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
                    view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },
                    show = { if (first) { first = false; Thread.sleep(TelemetryTuning.STALL_COORDINATOR_MS + 400) } },
                    automatic = { false },
                    nowNs = { testScheduler.currentTime * 1_000_000 })
                r.offer(Probe(s.probe().frame,0)); runCurrent()
                log.await { it.startsWith("event=stall_end component=coordinator") }
            } finally { StallWatchdog.close() }
            assertEquals(1, log.events.count { it.startsWith("event=stall component=coordinator") }, "${log.events}")
        }
    }
}
