package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.service.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.random.Random
import kotlin.test.*

internal object ScriptedScreen {
    private const val W = 80
    private const val H = 500
    private val device = object : GraphicsDevice() {
        override fun getType() = GraphicsDevice.TYPE_RASTER_SCREEN
        override fun getIDstring() = "replay"
        override fun getConfigurations(): Array<GraphicsConfiguration> = emptyArray()
        override fun getDefaultConfiguration(): GraphicsConfiguration = error("No display needed")
    }
    private val monitor = MonitorInfo(0,"test","test",Rectangle(0,0,W,H),1.0,1.0,true,device)
    fun probe(scroll: Int = 0, exposed: Boolean = false, page: Int = 1): Probe {
        val random = Random(page)
        val colors = IntArray(H + 200) { random.nextInt(0xffffff) }
        val image = BufferedImage(W,H,BufferedImage.TYPE_INT_RGB)
        for (y in 0 until H) for (x in 0 until W) {
            val source = if (y < 40) y else y + scroll
            image.setRGB(x,y,if (source >= H && !exposed) 0xffffff else colors[source] xor x)
        }
        return Probe(CapturedFrame(image, monitor, 1f, 1f),System.nanoTime())
    }
    fun patch(y: Int, text: String) = ReadingPatch(
        BufferedImage(20,10,BufferedImage.TYPE_INT_RGB),Rectangle(5,y,20,10),listOf(text))
    fun block(y: Int, text: String): OcrTextBlock {
        val box = BoundingBox(5f,y.toFloat(),25f,y+10f)
        return OcrTextBlock(box,text,1,10f,listOf(listOf(OcrWord(box,text))))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MotionReplayTest {
    private val s = ScriptedScreen
    private val route = TranslationRoute("es","en",TranslationEngineType.FAST_WEB)
    private val view = ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f)

    private fun TestScope.advanceTranslationWindow() {
        advanceTimeBy(25)
        runCurrent()
    }

    @Test fun blockedProviderDoesNotBlockTrackingOrLatestOcrAndLatePageReplyCannotPaint() = runTest {
        val scans = mutableListOf<Probe>()
        val displays = mutableListOf<DisplayUpdate>()
        val replies = CompletableDeferred<Unit>()
        val secondOcr = CompletableDeferred<Unit>()
        var calls = 0
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        queue.resolve(route,provider { mapOf("body" to "Body translated") },listOf("body")) {}
        val coordinator = ScanCoordinator(backgroundScope, route, queue,
            provider { keys -> calls++; replies.await(); keys.associateWith { "late" } },
            recognize = { frame ->
                scans += frame
                if (scans.size == 2) secondOcr.await()
                val words = if (scans.size <= 2) listOf(
                    Candidate(s.block(10,"title"),"Header"), Candidate(s.block(200,"body")),
                    Candidate(s.block(280,"waiting"))) else listOf(Candidate(s.block(100,"next"), "Page two"))
                Recognition(words,words.size,1)
            },
            prepare = { _, c, value -> listOf(s.patch(c.block.bounds.top.toInt(),value)) },
            view = { view }, show = { displays += it })
        coordinator.offer(s.probe()); runCurrent()
        fun shown() = displays.last().scene.patches.associate { it.lines.single() to it.box.y }
        assertEquals(mapOf("Header" to 10,"Body translated" to 200), shown())
        advanceTranslationWindow()
        assertEquals(1,calls)
        coordinator.offer(s.probe(scroll = 65)); runCurrent()
        assertEquals(mapOf("Header" to 10,"Body translated" to 135), shown())
        assertEquals(1,scans.size, "no OCR for verified overlap and blank newly exposed paper")
        val revealed = s.probe(scroll = 90, exposed = true)
        coordinator.offer(revealed); runCurrent()
        assertSame(revealed,scans.last())
        assertEquals(110,shown()["Body translated"])
        // Common browser chrome is not a license to keep the old page or install its reply.
        val turned = s.probe(page=2)
        for (y in 0 until 40) for (x in 0 until turned.frame.image.width) {
            turned.frame.image.setRGB(x,y,revealed.frame.image.getRGB(x,y))
        }
        coordinator.offer(turned); runCurrent()
        assertTrue(shown().isEmpty())
        val turn = displays.size
        val latest = s.probe(page=3)
        coordinator.offer(latest); runCurrent()
        assertEquals(2,scans.size, "only one outstanding recognition")
        secondOcr.complete(Unit); runCurrent()
        assertEquals(listOf(scans.first(),revealed,latest),scans)
        replies.complete(Unit); runCurrent()
        assertTrue(displays.drop(turn).flatMap { it.scene.patches }.all { it.lines == listOf("Page two") })
        assertEquals(mapOf("Page two" to 100),shown())
        assertEquals(1,calls)
    }


    @Test fun patchLostWhileItsBlockStillVerifiesIsLaidOutAgain() = runTest {
        val label = Candidate(s.block(200,"label"),"Label")
        val unrelated = Candidate(s.block(100,"unchanged"),"unchanged")
        val rejected = Candidate(s.block(300,"art"),"Artwork")
        val calls = mutableListOf<String>()
        val displays = mutableListOf<DisplayUpdate>()
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local labels") }, recognize = { Recognition(listOf(label,unrelated,rejected),3,1) },
            prepare = { _,c,v ->
                calls += c.block.text
                if (c == rejected) emptyList() else listOf(s.patch(200,v).copy(
                    pixels = BufferedImage(40,10,BufferedImage.TYPE_INT_RGB),box = Rectangle(5,200,40,10)))
            }, view = { view },show = { displays += it })
        coordinator.offer(s.probe()); runCurrent()
        val edit = s.probe()
        edit.frame.image.setRGB(35,205,edit.frame.image.getRGB(35,205) xor 0xffffff)
        coordinator.offer(edit); runCurrent()
        assertEquals(2,calls.count { it == "label" })
        assertEquals(1,calls.count { it == "art" })
        assertFalse("unchanged" in calls)
        assertEquals(listOf("Label"),displays.last().scene.patches.single().lines)
    }

    @Test fun ambiguousLineShiftDoesNotLeavePartOfAVerifiedParagraphMissing() = runTest {
        val old = s.probe()
        val next = s.probe(scroll=30,exposed=true)
        val otherPane = s.probe(scroll=60,exposed=true)
        val a = old.frame.image
        val b = next.frame.image
        for (y in 0 until b.height) for (x in 40 until b.width)
            b.setRGB(x,y,otherPane.frame.image.getRGB(x,y))
        // One line occurs at both proposed shifts, but its entire paragraph matches only at -30.
        for (y in 200 until 210) for (x in 5 until 25) b.setRGB(x,y-60,a.getRGB(x,y))
        val block = s.block(200,"paragraph").copy(bounds=BoundingBox(5f,200f,25f,230f))
        val motion = FrameMotion(old,next)
        assertNull(motion.offset(Rectangle(5,200,20,10)))
        assertEquals(-30,motion.offset(block.bounds.physical(old.frame)))
        var calls = 0
        var display: DisplayUpdate? = null
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local") }, recognize = { Recognition(listOf(Candidate(block,"Paragraph text")),1,1) },
            prepare = { _,c,_ ->
                calls++
                val y = c.block.bounds.top.toInt()
                listOf(s.patch(y,"first line"),s.patch(y+20,"second line"))
            }, automatic = { false },view = { view },show = { display = it })
        coordinator.offer(old); runCurrent()
        coordinator.offer(next); runCurrent()
        assertEquals(2,calls)
        assertEquals(setOf(170,190),display!!.scene.patches.map { it.box.y }.toSet())
    }

    @Test fun neighbourDisplacedByNewLayoutIsReconsideredWithoutSpinning() = runTest {
        for (canFit in listOf(true,false)) {
            val reply = CompletableDeferred<Unit>()
            val local = Candidate(s.block(200,"first"),"First label")
            val other = s.block(200,"second").copy(bounds=BoundingBox(30f,200f,50f,210f))
            var attempts = 0
            var room = canFit
            var latest: DisplayUpdate? = null
            val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
            val coordinator = ScanCoordinator(backgroundScope,route,queue,
                provider { keys -> reply.await(); keys.associateWith { "Second label" } },
                recognize = { Recognition(listOf(local,Candidate(other)),2,1) },
                prepare = { _,c,text ->
                    val rect = if (c == local) {
                        attempts++
                        Rectangle(5,200,if (attempts == 1 || !room) 40 else 20,10)
                    } else Rectangle(30,200,20,10)
                    listOf(s.patch(200,text).copy(box=rect,pixels=BufferedImage(rect.width,10,BufferedImage.TYPE_INT_RGB)))
                }, automatic = { false },view = { view },show = { latest = it })
            coordinator.offer(s.probe()); runCurrent()
            assertEquals(1,attempts)
            advanceTranslationWindow()
            reply.complete(Unit); runCurrent()
            assertEquals(2,attempts)
            assertEquals(if (canFit) setOf("First label","Second label") else setOf("Second label"),
                latest!!.scene.patches.map { it.lines.single() }.toSet())
            if (!canFit) {
                room = true
                val changed = s.probe()
                changed.frame.image.setRGB(27,205,0)
                coordinator.offer(changed); runCurrent()
                assertEquals(3,attempts)
                assertEquals(2,latest!!.scene.patches.size)
            }
        }
    }

    @Test fun throwingShowDoesNotTerminateTheFrameLoop() = runTest {
        var fail = true
        var shown: DisplayUpdate? = null
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local") }, recognize = { Recognition(listOf(Candidate(s.block(200,"text"),"Result")),1,1) },
            prepare = { _,c,v -> listOf(s.patch(c.block.bounds.top.toInt(),v)) },
            view = { view },show = {
                if (fail && it.scene.patches.isNotEmpty()) { fail = false; error("paint failed") }
                shown = it
            })
        coordinator.offer(s.probe()); runCurrent()
        coordinator.offer(s.probe(scroll=20)); runCurrent()
        assertEquals(180,shown!!.scene.patches.single().box.y)
    }

    @Test fun layoutFailureRetriesOnAStaticFrameWithBackoff() = runTest {
        var attempts = 0
        var shown: DisplayUpdate? = null
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local") }, recognize = { Recognition(listOf(Candidate(s.block(200,"text"),"Result")),1,1) },
            prepare = { _,_,v ->
                if (++attempts == 1) error("temporary layout failure")
                listOf(s.patch(200,v))
            },view = { view },show = { shown = it })
        coordinator.offer(s.probe()); runCurrent()
        assertEquals(1,attempts)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(2,attempts)
        assertEquals(listOf("Result"),shown!!.scene.patches.single().lines)
    }


    @Test fun delayedLayoutUsesPhysicalDisplacementAt125And150Percent() = runTest {
        for ((scale,startY) in listOf(1.25f to 2000,1.5f to 3075)) {
            val sy = 1f/scale
            val seed = s.probe().frame
            val width = 32
            val height = 3300
            val random = Random(21)
            val colors = IntArray(height+4) { random.nextInt(0xffffff) }
            fun frame(shift: Int): Probe {
                val image = BufferedImage(width,height,BufferedImage.TYPE_INT_RGB)
                for (y in 0 until height) for (x in 0 until width) image.setRGB(x,y,colors[y+shift] xor x)
                return Probe(seed.copy(image=image,captureToLogicalY=sy),System.nanoTime())
            }
            val release = CompletableDeferred<Unit>()
            var prepares = 0
            var latest: DisplayUpdate? = null
            val block = s.block(0,"source").let { b ->
                val bounds = BoundingBox(5f,startY*sy,25f,(startY+10)*sy)
                b.copy(bounds=bounds,lines=listOf(listOf(OcrWord(bounds,b.text))))
            }
            val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
                provider { error("local") }, recognize = { Recognition(listOf(Candidate(block,"Result")),1,1) },
                prepare = { _,_,v -> prepares++; release.await(); listOf(s.patch(startY,v)) },
                automatic = { false },view = { view.copy(y=3000f,height=3100f) },show = { latest = it })
            for (shift in 0..3) { coordinator.offer(frame(shift)); runCurrent() }
            release.complete(Unit); runCurrent()
            assertEquals(1,prepares,"layout restarted at scale $scale")
            assertEquals(startY-3,latest!!.scene.patches.single().box.y)
        }
    }

    @Test fun animatedEditsAreThrottledButVerifiedScrollGetsImmediateOcr() = runTest {
        val scans = mutableListOf<Long>()
        val frames = mutableListOf<Probe>()
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("no candidates") },recognize = { frames += it; scans += testScheduler.currentTime; Recognition(emptyList(),1,1) },
            prepare = { _,_,_ -> emptyList() },view = { view },show = {},
            nowNs = { testScheduler.currentTime*1_000_000 })
        fun offer(p: Probe) {
            coordinator.offer(Probe(p.frame,testScheduler.currentTime*1_000_000))
            runCurrent()
        }
        offer(s.probe())
        repeat(22) { i ->
            advanceTimeBy(25)
            val p = s.probe()
            if (i%2 == 0) p.frame.image.setRGB(35,205,0)
            offer(p)
        }
        assertTrue(scans.size in 2..3,"unexpected OCR starts: $scans")
        assertTrue(scans.drop(1).zipWithNext().all { (a,b) -> b-a >= 350 })
        val before = scans.size
        val revealed = s.probe(scroll=30,exposed=true)
        offer(revealed)
        assertEquals(before+1,scans.size)
        assertSame(revealed.frame,frames.last().frame)
    }

    @Test fun blockedOcrPostsOnlyOneBusyTransition() = runTest {
        val release = CompletableDeferred<Unit>()
        val statuses = mutableListOf<Boolean>()
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("no candidates") },recognize = { release.await(); Recognition(emptyList(),1,1) },
            prepare = { _,_,_ -> emptyList() },view = { view },show = {},status = { busy,_ -> statuses += busy })
        repeat(6) { i -> coordinator.offer(s.probe(scroll=i,exposed=true)); runCurrent() }
        assertEquals(listOf(true),statuses)
        release.complete(Unit); runCurrent()
        assertEquals(listOf(true,false),statuses)
    }


    @Test fun delayedRetryDoesNotRestoreLayoutFromThePreviousPage() = runTest {
        var oldAttempts = 0
        var pages = 0
        var shown: DisplayUpdate? = null
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("local") },
            recognize = {
                val label = if (++pages == 1) "old result" else "new result"
                Recognition(listOf(Candidate(s.block(200,"text"),label)),1,1)
            },
            prepare = { _,_,v ->
                if (v == "old result") { oldAttempts++; error("obsolete layout") }
                listOf(s.patch(200,v))
            },view = { view },show = { shown = it })
        coordinator.offer(s.probe()); runCurrent()
        coordinator.offer(s.probe(page=2)); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(1,oldAttempts)
        assertEquals(listOf("new result"),shown!!.scene.patches.single().lines)
    }

    @Test fun metricsStartAtActualInkPaintNotPublicationOrAnUntranslatedClip() {
        val probe = s.probe()
        val patch = s.patch(90,"Translated")
        val scan = ScanPaint(1,100_000_000)
        val trace = PaintTrace(scan, MotionPaint(150_000_000))
        val scene = ReadingScene(probe,listOf(patch))
        val update = DisplayUpdate(scene,mapOf(patch to trace))
        val events = mutableListOf<String>()
        update.painted(Rectangle(0,0,80,89),200_000_000) { events += it }
        assertTrue(events.isEmpty())
        repeat(2) { update.painted(Rectangle(0,90,80,4),210_000_000) { events += it } }
        assertEquals(1,events.count { "firstPaintMs=110" in it })
        assertEquals(1,events.count { "motionToPaintMs=60" in it })
    }

    @Test fun transparentPixelsAndPixelsIdenticalToTheSourceAreNotFirstPaint() {
        val frame = s.probe()
        val patch = s.patch(90,"ink").let { it.copy(pixels = BufferedImage(20,10,BufferedImage.TYPE_INT_ARGB)) }
        patch.pixels.setRGB(0,0,frame.frame.image.getRGB(5,90))
        patch.pixels.setRGB(0,9,-1)
        val events = mutableListOf<String>()
        val update = DisplayUpdate(ReadingScene(frame,listOf(patch)),mapOf(patch to PaintTrace(ScanPaint(1,0))))
        update.painted(Rectangle(0,90,80,9),1_000_000) { events += it }
        assertTrue(events.isEmpty())
        update.painted(Rectangle(0,99,80,1),2_000_000) { events += it }
        assertEquals(1,events.count { "firstPaintMs=2" in it })
    }

    @Test fun samePageEmptyRecognitionBacksOffWithoutCachingTheEmptyPage() = runTest {
        var clock = 1_000_000_000L
        var calls = 0
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("no texts") },recognize = { calls++; Recognition(emptyList(),0,0) },
            prepare = { _,_,_ -> emptyList() },view = { view },show = {},nowNs = { clock })
        val frame = s.probe().frame
        fun tick(ms: Int) { clock += ms*1_000_000L; coordinator.offer(Probe(frame,clock)); runCurrent() }
        tick(0); tick(999)
        assertEquals(1,calls)
        tick(1); tick(1999)
        assertEquals(2,calls)
        tick(1)
        assertEquals(3,calls)
    }

    @Test fun slowRecognitionCanSupplyVerifiedOverlapWhileANewerFrameIsBeingRecognized() = runTest {
        val first = CompletableDeferred<Unit>()
        val next = CompletableDeferred<Unit>()
        val displays = mutableListOf<DisplayUpdate>()
        var count = 0
        val coordinator = ScanCoordinator(backgroundScope, route, TranslationQueue(backgroundScope),
            provider { error("local label") },
            recognize = {
                count++
                if (count == 1) first.await() else next.await()
                Recognition(listOf(Candidate(s.block(200,"body"),"Translated")),1,1)
            },
            prepare = { _,c,value -> listOf(s.patch(c.block.bounds.top.toInt(),value)) },
            view = { view }, show = { displays += it })
        coordinator.offer(s.probe()); runCurrent()
        coordinator.offer(s.probe(scroll=80,exposed=true)); runCurrent()
        first.complete(Unit); runCurrent()
        assertEquals(2,count)
        assertEquals(120,displays.last().scene.patches.single().box.y)
    }

    @Test fun burstOfCapturesUsesLatestProbeWithoutRecognizingQueuedIntermediateFrames() = runTest {
        val seen = mutableListOf<Probe>()
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("not required") },
            recognize = { seen += it; Recognition(emptyList(),0,1) },
            prepare = { _,_,_ -> emptyList() },view = { view },show = {})
        runCurrent()
        coordinator.offer(s.probe()); coordinator.offer(s.probe(page=2))
        val last = s.probe(page=3)
        coordinator.offer(last)
        runCurrent()
        assertEquals(listOf(last),seen)
    }

    @Test fun firstReadyPatchDoesNotWaitForTheRestOfTheLayoutBatch() = runTest {
        val slow = CompletableDeferred<Unit>()
        var display: DisplayUpdate? = null
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val coordinator = ScanCoordinator(backgroundScope,route,queue,
            provider { keys -> keys.associateWith { "translated $it" } },
            recognize = { Recognition(listOf(Candidate(s.block(170,"near")),Candidate(s.block(100,"far"))),2,1) },
            prepare = { _,c,text ->
                if (c.block.text == "far") slow.await()
                listOf(s.patch(c.block.bounds.top.toInt(),text))
            },view = { view },show = { display = it })
        coordinator.offer(s.probe()); runCurrent()
        advanceTranslationWindow()
        assertEquals(listOf("translated near"),display!!.scene.patches.single().lines)
        slow.complete(Unit); runCurrent()
        assertEquals(2,display!!.scene.patches.size)
    }

    @Test fun manualModeVerifiesMotionButDoesNotRecognizeANewPageUntilRequested() = runTest {
        var scans = 0
        var latest: DisplayUpdate? = null
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { error("not requested") },
            recognize = { scans++; Recognition(listOf(Candidate(s.block(200,"source"),"Result")),1,1) },
            prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
            view = { view }, show = { latest = it }, automatic = { false })
        coordinator.offer(s.probe()); runCurrent()
        assertEquals(1,latest!!.scene.patches.size)
        coordinator.offer(s.probe(page=2)); runCurrent()
        assertTrue(latest!!.scene.patches.isEmpty())
        assertEquals(1,scans)
    }

    @Test fun curtainDragUsesPrefetchAndReprioritizesTheExistingRecognition() = runTest {
        val calls = mutableListOf<List<String>>()
        val displays = mutableListOf<DisplayUpdate>()
        var curtain = view.copy(y=200f)
        var scans = 0
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val coordinator = ScanCoordinator(backgroundScope,route,queue,
            provider { keys -> calls += keys; keys.associateWith { "result $it" } },
            recognize = {
                scans++
                Recognition(listOf(470,225,100,185).map { Candidate(s.block(it,"row $it")) },4,1)
            },
            prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
            view = { curtain },show = { displays += it })
        coordinator.offer(s.probe()); runCurrent()
        advanceTranslationWindow()
        // Viewport keys first, then row 470 (on screen below the lookahead) in its own tail request.
        assertEquals(listOf(listOf("row 185","row 100","row 225"),listOf("row 470")),calls)
        assertTrue(displays.last().scene.patches.any { it.box.y == 225 })
        assertTrue(displays.last().scene.patches.none { it.box.y == 470 },"Tail must not be painted")
        curtain = curtain.copy(y=240f)
        coordinator.viewportChanged(); runCurrent()
        advanceTranslationWindow() // Give an unexpected miss time to dispatch, too.
        assertEquals(2,calls.size)
        curtain = curtain.copy(y=480f)
        coordinator.viewportChanged(); runCurrent()
        advanceTranslationWindow()
        assertEquals(2,calls.size,"Row 470 was prefetched as tail: a cache hit, not a new request")
        assertTrue(displays.last().scene.patches.any { it.box.y == 470 })
        assertEquals(1,scans)
    }
}

