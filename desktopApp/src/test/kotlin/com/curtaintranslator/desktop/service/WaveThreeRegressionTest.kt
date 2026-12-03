package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.shared.model.CurtainDirection.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import java.awt.Rectangle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class WaveThreeRegressionTest {
    private val s = ScriptedScreen
    private val route = TranslationRoute("es","en",FAST_WEB)
    private val all = ReadingView(490f,500f,ABOVE_TRANSLATED,80f)
    private fun DisplayUpdate.positions() = scene.patches.associate { it.lines.single() to it.box.y }
    private fun TestScope.ns() = testScheduler.currentTime*1_000_000L

    @Test fun regroupRetiresTheOldLineBeforeTheParagraphReplyEvenWhenLayoutRejectsIt() = runTest {
        val a = s.block(200,"primera")
        val b = s.block(220,"segunda")
        val ab = a.copy(bounds=a.bounds.copy(bottom=b.bounds.bottom),text="primera segunda",
            lineCount=2,lines=a.lines+b.lines)
        val neighbour = Candidate(s.block(210,"otro"),"Neighbour")
        val reply = CompletableDeferred<Unit>()
        var pages = 0
        var rejected = false
        val draws = mutableListOf<DisplayUpdate>()
        val r = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope,coalescingWindowMs=0),
            provider { keys -> reply.await(); keys.associateWith { "New paragraph" } },
            recognize = {
                val words = if (++pages == 1) listOf(Candidate(a,"First"),neighbour) else listOf(Candidate(ab))
                Recognition(words,words.size,1)
            }, prepare = { _,c,text ->
                if (c.block == ab) { rejected=true; emptyList() } else listOf(s.patch(c.block.bounds.top.toInt(),text))
            }, view = { all },show = { draws += it },nowNs = { ns() })
        r.offer(Probe(s.probe().frame,ns())); runCurrent()
        assertEquals(setOf("First","Neighbour"),draws.last().positions().keys)
        advanceTimeBy(400)
        val changed = s.probe().frame
        changed.image.setRGB(6,250,0)
        r.offer(Probe(changed,ns())); runCurrent()
        assertEquals(2,pages)
        assertEquals(mapOf("Neighbour" to 210),draws.last().positions())
        val atRegroup = draws.lastIndex
        reply.complete(Unit); runCurrent()
        assertTrue(rejected)
        assertTrue(draws.drop(atRegroup).all { it.positions() == mapOf("Neighbour" to 210) })
    }

    @Test fun overlappingSecondColumnAndLateOldFullNeverRollBackItsPrediction() = runTest {
        val beginColumn = CompletableDeferred<Unit>()
        val returnColumn = CompletableDeferred<Unit>()
        val returnFull = CompletableDeferred<Unit>()
        val initial = s.probe().frame
        var live = initial
        var script = false
        initial.readStrips = { _,cols ->
            cols.mapIndexed { i,col ->
                if (script && i == 1) beginColumn.await()
                val start = ns()
                if (script && i == 1) returnColumn.await()
                col.rows(live.image).during(start,ns())
            }
        }
        val draws = mutableListOf<DisplayUpdate>()
        val r = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local") }, recognize = {
                Recognition(listOf(Candidate(s.block(10,"head"),"Header"),Candidate(s.block(200,"body"),"Body")),2,1)
            }, prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text).let {
                if (text=="Body") it.copy(box=Rectangle(56,200,20,10)) else it
            }) }, view = { all },show = { draws += it },nowNs = { ns() })
        r.offer(Probe(initial,ns())); runCurrent()
        script = true
        advanceTimeBy(11) // First column captured at 10. The second hasn't started.
        backgroundScope.launch {
            val start = ns()
            returnFull.await()
            r.offer(Probe(initial,start,ns()))
        }
        runCurrent()
        advanceTimeBy(2); beginColumn.complete(Unit); runCurrent()
        live = s.probe(30).frame
        advanceTimeBy(2); returnColumn.complete(Unit); runCurrent()
        assertEquals(170,draws.last().positions()["Body"])
        val start = draws.size
        advanceTimeBy(3); returnFull.complete(Unit); runCurrent()
        assertEquals(mapOf("Header" to 10),draws.last().positions())
        assertTrue(draws.drop(start).none { it.positions()["Body"] == 200 })
        advanceTimeBy(4); runCurrent() // First non-overlapping strip agrees with the proposed shift.
        assertEquals(170,draws.last().positions()["Body"])
        r.offer(Probe(live,ns())); runCurrent()
        assertEquals(170,draws.last().positions()["Body"])
    }

    @Test fun matchingButStillOverlappingColumnCannotReleaseADispute() {
        val full = Probe(s.probe().frame,5,20)
        val box = Rectangle(5,200,20,10)
        val column = StripColumn.plan(full.frame,listOf(box)).single()
        val conflicts = StripConflicts()
        fun offset(frame: CapturedFrame, start: Long, end: Long) =
            StripRegistration(full.frame,listOf(column.rows(frame.image).during(start,end)),full,true,conflicts).offset(box)
        assertNull(offset(s.probe(30).frame,8,11))
        assertNull(offset(full.frame,13,16))
        assertEquals(0,offset(full.frame,21,23))
    }

    @Test fun delayedEdtLayoutAndPreviouslyInstalledPaintBothRejectNewStripEvidence() = runTest {
        val initial = s.probe().frame
        var live = initial
        initial.readStrips = { _,cols -> cols.map { it.rows(live.image) } }
        val state = DesktopCurtainState(isActive=true,excludeFromCaptureVerified=true,monitors=listOf(initial.monitor))
        val layout = CompletableDeferred<Unit>()
        val edt = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val draws = mutableListOf<DisplayUpdate>()
        lateinit var r: ScanCoordinator
        r = ScanCoordinator(backgroundScope,state.route(),TranslationQueue(backgroundScope),provider { error("local") },
            recognize = { Recognition(listOf(Candidate(s.block(200,"body"),"Body"),Candidate(s.block(140,"late"),"Later")),2,1) },
            prepare = { _,c,text ->
                if (text=="Later") layout.await()
                listOf(s.patch(c.block.bounds.top.toInt(),text))
            }, view = { all }, show = { u ->
                fun install() {
                    if (isReadingPaintFresh(u,state,true,r::matchesLatest)) draws += u else r.deferDisplay()
                }
                if ("Later" in u.positions() && waiting.count != 0L) {
                    val installed = CompletableDeferred<Unit>()
                    SwingUtilities.invokeLater {
                        try {
                            waiting.countDown()
                            check(edt.await(5,TimeUnit.SECONDS))
                            install()
                            installed.complete(Unit)
                        } catch (e: Throwable) { installed.completeExceptionally(e) }
                        finally { returned.countDown() }
                    }
                    installed.await()
                } else SwingUtilities.invokeAndWait { install() }
            }, nowNs = { ns() })
        r.offer(Probe(initial,ns())); runCurrent()
        layout.complete(Unit); runCurrent()
        val before = draws.size
        try {
            assertTrue(waiting.await(5,TimeUnit.SECONDS))
            live = s.probe(24).frame
            advanceTimeBy(12); runCurrent()
            assertFalse(isReadingPaintFresh(draws.last(),state,true,r::matchesLatest),"recording/live paint gate")
        } finally { edt.countDown() }
        assertTrue(returned.await(5,TimeUnit.SECONDS)); runCurrent()
        assertTrue(draws.drop(before).none { it.positions()["Later"] == 140 })
        assertEquals(mapOf("Body" to 176,"Later" to 116),draws.last().positions())
    }

    @Test fun twoLocalAnimationsLeaveInterveningTextVisibleAndPollingIdle() = runTest {
        val initial = s.probe().frame
        var live = initial
        val blink = s.probe().frame
        for (y in (60..62)+(320..326)) for (x in 5..10) blink.image.setRGB(x,y,0)
        val samples = mutableListOf<Long>()
        initial.readStrips = { _,cols -> samples += testScheduler.currentTime; cols.map { it.rows(live.image) } }
        blink.readStrips = initial.readStrips
        val draws = mutableListOf<DisplayUpdate>()
        val r = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),provider { error("local") },
            recognize = { Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1) },
            prepare = { _,_,text -> listOf(s.patch(200,text)) },view = { all },show = { draws += it }, nowNs = { ns() })
        r.offer(Probe(initial,ns())); runCurrent()
        val before = draws.lastIndex
        repeat(40) { i ->
            live = if (i%2 == 0) blink else initial
            advanceTimeBy(80); runCurrent()
            r.offer(Probe(live,ns())); runCurrent() // Full verification also sees each blink.
        }
        assertTrue(draws.drop(before).all { it.positions()["Body"] == 200 })
        val intervals = samples.filter { it > 1800 }.zipWithNext { a,b -> b-a }
        assertTrue(intervals.isNotEmpty() && intervals.all { it in 60L..100L },"poll intervals: $intervals")
    }

    @Test fun replacingViewportDemandKeepsCommonDeadlineAndOnScreenTailKeys() = runTest {
        val calls = mutableListOf<Pair<Long,List<String>>>()
        var view = all.copy(y=180f,direction=BAND_ONLY,band=110f)
        val queue = TranslationQueue(backgroundScope,nowMs={ testScheduler.currentTime },coalescingWindowMs=25)
        val r = ScanCoordinator(backgroundScope,route,queue,provider { keys ->
            calls += testScheduler.currentTime to keys
            keys.associateWith { "ok" }
        },recognize = { Recognition(listOf(Candidate(s.block(220,"comun")),Candidate(s.block(100,"antes")),
            // A block tracked past the bottom edge (screen height 500) is not on screen at all.
            Candidate(s.block(340,"despues")),Candidate(s.block(520,"fuera"))),4,1) },prepare = { _,_,_ -> emptyList() },
            view = { view },show = {},nowNs = { ns() })
        r.offer(Probe(s.probe().frame,ns())); runCurrent()
        repeat(3) { i ->
            advanceTimeBy(8)
            view = view.copy(y=if (i%2 == 0) 260f else 180f)
            r.viewportChanged(); runCurrent()
        }
        assertTrue(calls.isEmpty())
        advanceTimeBy(1); runCurrent()
        // "antes" left the viewport but is still on the page: it stays as tail, after the viewport keys,
        // in its own request (a viewport request never carries tail keys).
        assertEquals(listOf(25L to listOf("comun","despues"),25L to listOf("antes")),calls)
        advanceTimeBy(5_000); runCurrent()
        assertTrue(calls.none { "fuera" in it.second },"Off-screen key must be dropped: $calls")
    }
}
