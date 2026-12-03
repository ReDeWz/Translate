package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import com.curtaintranslator.desktop.util.ReadingLog
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.SinglePixelPackedSampleModel
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Immutable capture evidence travels with the recognition ticket (not with a thread).
 * In particular, conflated frames still count towards the last full anchor's lifetime. */
internal class OcrObservation(val sequence: Long,val probe: Probe,val motion: FrameMotion?) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OcrObservation>
}

internal class IncrementalOcr(private val report: (BandStats)->Unit,
                              private val lines: LineOcrCache = LineOcrCache(),
                              private val recognize: suspend (CapturedFrame, String) -> OcrScanResult) {
    constructor(recognize: suspend (CapturedFrame,String)->OcrScanResult) : this({ s ->
        ReadingLog.event("event=ocr_band bandRows=${s.bandRows} marginRows=${s.marginRows} " +
            "reusedLines=${s.reusedLines} ocrMs=${s.ocrMs} fallbackReason=${s.fallbackReason.name}")
    },recognize=recognize)

    private data class Snapshot(val probe: Probe,val lang: String,val result: OcrScanResult,val fullSequence: Long)
    private val lock = Mutex()
    private var previous: Snapshot? = null
    private var sequence = 0L
    private val pixels = PixelHasher()
    // At most 32 x (4,000 line rectangles + 8,192 sets of four floats), never screen buffers.
    private val witnesses = object : LinkedHashMap<Long,BandWitness>(32,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long,BandWitness>?) = size>32
    }

    suspend fun scan(frame: CapturedFrame, lang: String, force: Boolean = false): OcrScanResult = lock.withLock {
        val start = System.nanoTime()
        val observation = coroutineContext[OcrObservation]?.takeIf { it.probe.frame===frame }
        sequence = observation?.sequence ?: (sequence+1)
        val now = observation?.probe ?: Probe(frame,sequence)
        val last = previous
        val old = last?.probe?.frame
        var reason = when {
            force -> BandFallback.FORCED
            last==null || old==null -> BandFallback.FIRST
            old.monitor!=frame.monitor -> BandFallback.MONITOR
            last.lang!=lang -> BandFallback.LANGUAGE
            old.captureToLogicalX!=frame.captureToLogicalX || old.captureToLogicalY!=frame.captureToLogicalY -> BandFallback.SCALE
            old.image.width!=frame.image.width || old.image.height!=frame.image.height -> BandFallback.SIZE
            else -> BandFallback.NONE
        }
        val motion = if (reason!=BandFallback.NONE || last==null) null else
            observation?.motion?.takeIf { it.from===last.probe } ?: FrameMotion(last.probe,now)
        if (motion?.identical==true && last!=null) return@withLock last.result.copy(ocrLatencyMs=0,mode="identical")
        if (reason!=BandFallback.NONE) {
            witnesses.clear()
            lines.clear()
        } else if (last!=null && sequence-last.fullSequence !in 0L..MAX_ANCHOR_AGE)
            reason=BandFallback.STALE
        val plan = if (reason==BandFallback.NONE && motion!=null && last!=null) BandOcr.plan(motion,last.result)
            else BandPlan(reason)
        reason=plan.reason
        // The helper has no crop-invariance contract. A new page gets a full reference;
        // a scroll-back can use its line inventory, but MUST reproduce its certificate.
        val digest by lazy { pixels.hash(frame.image,Rectangle(frame.image.width,frame.image.height)) }
        var reused=0
        var accepted: OcrScanResult?=null
        if (reason==BandFallback.NONE && last!=null) {
            val witness=witnesses[digest]
            if (witness==null) reason=BandFallback.UNVALIDATED else {
                val read=try { BandOcr.read(frame,lang,last.result,plan,witness.lines,lines,recognize) }
                    catch (e: CancellationException) { throw e }
                    // A crop deadline fails this scan; a full pass now could hold the lock for a
                    // second deadline. The next frame retries.
                    catch (e: java.io.InterruptedIOException) { throw e }
                    catch (e: java.io.IOException) { null } // A failed crop is not an authoritative empty band.
                if (read==null) reason=BandFallback.CROP_ERROR else {
                    reused=read.reused
                    if (witness.accepts(frame,read.result)) {
                        accepted=read.result
                        read.nativeLines.forEach { lines.put(frame,lang,it) }
                    } else reason=BandFallback.DRIFT
                }
            }
        }
        val result=accepted ?: recognize(frame,lang)
        if (accepted==null && result.blocks.isNotEmpty()) {
            val rows=result.blocks.flatMap { it.lines }
            if (rows.size<=4000 && rows.sumOf { it.size.toLong() }<=8192) {
                for (line in rows) lines.put(frame,lang,line)
                witnesses[digest]=BandWitness.from(frame,result)
            }
        }
        previous=if (result.blocks.isEmpty()) null else Snapshot(now,lang,result,
            if (accepted!=null) checkNotNull(last).fullSequence else sequence)
        report(BandStats(plan.panes.sumOf { it.core.height },plan.panes.sumOf { it.crop.height-it.core.height },
            reused,(System.nanoTime()-start)/1_000_000,reason))
        result
    }

    companion object {
        private const val MAX_ANCHOR_AGE = 12L
        fun samePixels(a: BufferedImage, b: BufferedImage): Boolean {
            if (a.width != b.width || a.height != b.height) return false
            val p = packed(a) ?: return false
            val q = packed(b) ?: return false
            return p.contentEquals(q)
        }

        /** Parent-buffer offsets and strides on cropped images are not screen coordinates. */
        internal fun packed(img: BufferedImage): IntArray? {
            val r = img.raster
            val sm = r.sampleModel as? SinglePixelPackedSampleModel ?: return null
            val buf = r.dataBuffer as? DataBufferInt ?: return null
            if (img.type != BufferedImage.TYPE_INT_RGB || sm.scanlineStride != img.width ||
                r.sampleModelTranslateX != 0 || r.sampleModelTranslateY != 0 || buf.offset != 0 ||
                buf.numBanks != 1) return null
            return buf.data
        }
    }
}
