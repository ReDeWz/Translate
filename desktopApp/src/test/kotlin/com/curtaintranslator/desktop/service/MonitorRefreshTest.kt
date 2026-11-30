package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.capture.Probe
import com.curtaintranslator.desktop.capture.ScriptedScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.awt.Rectangle
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class MonitorRefreshTest {
    @Test fun monitorRefreshKeepsOrRebindsTheActiveEpochByCaptureGeometry() = runTest {
        val screen = ScriptedScreen
        val monitor = screen.probe().frame.monitor
        val other = monitor.copy(id="other",isPrimary=false)
        val state = MutableStateFlow(DesktopCurtainState(
            isActive=true,excludeFromCaptureVerified=true,monitors=listOf(monitor,other)))
        val painted = mutableListOf<Int>()
        var sessions = 0
        fun bind(): ScanCoordinator {
            val id = ++sessions
            val epoch = state.value
            return ScanCoordinator(backgroundScope,epoch.route(),TranslationQueue(backgroundScope),
                provider { error("local label") },
                recognize = { Recognition(listOf(Candidate(screen.block(90,"label"),"Result")),1,1) },
                prepare = { _,_,text -> listOf(screen.patch(90,text)) },
                view = { epoch.readingView() },show = {
                    if (state.value.canDisplay(epoch) && it.scene.patches.isNotEmpty()) painted += id
                })
        }
        var reader = bind()
        fun refresh(monitors: List<MonitorInfo>) = state.refreshCaptureMonitors(monitors) { next ->
            assertEquals(next,state.value.selectedMonitor)
            reader = bind()
        }
        fun offer(target: ScanCoordinator, device: MonitorInfo, page: Int = 1) {
            val probe = screen.probe(page=page)
            target.offer(Probe(probe.frame.copy(monitor=device),probe.timeNs))
            runCurrent()
        }
        val renamed = monitor.copy(index=1,label="renamed",isPrimary=false)
        refresh(listOf(other,renamed))
        assertEquals(renamed,state.value.selectedMonitor)
        offer(reader,monitor)
        assertEquals(1,painted.last())
        val old = reader
        val resized = renamed.copy(logicalBounds=Rectangle(100,0,180,510))
        refresh(listOf(other,resized))
        assertEquals(2,sessions)
        painted.clear()
        offer(old,monitor,page=2)
        assertTrue(painted.isEmpty())
        offer(reader,resized)
        assertEquals(2,painted.last())
        val scaled = resized.copy(scaleX=1.5,scaleY=1.5)
        refresh(listOf(other,scaled))
        offer(reader,scaled)
        assertEquals(3,painted.last())
    }
}
