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

    @Test fun blockedProviderDoesNotBlockTrackingOrLatestOcrAndLatePageReplyCannotPaint() = runTest {
        val scans = mutableListOf<Probe>()
        val displays = mutableListOf<DisplayUpdate>()
        val replies = CompletableDeferred<Unit>()
        val secondOcr = CompletableDeferred<Unit>()
        var calls = 0
        val queue = TranslationQueue(backgroundScope)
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
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { keys -> keys.associateWith { "translated $it" } },
            recognize = { Recognition(listOf(Candidate(s.block(170,"near")),Candidate(s.block(100,"far"))),2,1) },
            prepare = { _,c,text ->
                if (c.block.text == "far") slow.await()
                listOf(s.patch(c.block.bounds.top.toInt(),text))
            },view = { view },show = { display = it })
        coordinator.offer(s.probe()); runCurrent()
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
        val coordinator = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope),
            provider { keys -> calls += keys; keys.associateWith { "result $it" } },
            recognize = {
                scans++
                Recognition(listOf(470,225,100,185).map { Candidate(s.block(it,"row $it")) },4,1)
            },
            prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
            view = { curtain },show = { displays += it })
        coordinator.offer(s.probe()); runCurrent()
        assertEquals(listOf(listOf("row 185","row 100","row 225")),calls)
        assertTrue(displays.last().scene.patches.any { it.box.y == 225 })
        curtain = curtain.copy(y=240f)
        coordinator.viewportChanged(); runCurrent()
        assertEquals(1,calls.size)
        curtain = curtain.copy(y=480f)
        coordinator.viewportChanged(); runCurrent()
        assertEquals(listOf("row 470"),calls.last())
        assertEquals(1,scans)
    }
}

