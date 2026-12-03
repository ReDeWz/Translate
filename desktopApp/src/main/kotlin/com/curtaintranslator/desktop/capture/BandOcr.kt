package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.math.abs

internal enum class BandFallback {
    NONE, FIRST, FORCED, MONITOR, LANGUAGE, SCALE, SIZE, STALE, NO_SCROLL, LANES_DISAGREE,
    UNEXPLAINED, TOO_TALL, SHORT_CONTEXT, SEAM, UNVALIDATED, DRIFT, CROP_ERROR
}

internal data class BandStats(val bandRows: Int,val marginRows: Int,val reusedLines: Int,val ocrMs: Long,
                              val fallbackReason: BandFallback)
internal data class BandPane(val lane: Rectangle,val dy: Int,val core: Rectangle,val crop: Rectangle)
internal data class BandPlan(val reason: BandFallback,val panes: List<BandPane> = emptyList(),val margin: Int = 0)
internal data class BandRead(val result: OcrScanResult,val reused: Int,val nativeLines: List<List<OcrWord>>)

// Native boxes have already been scaled by the engine. Add an origin once; preserve the
// floor/ceil pixel convention used for patch verification, also at fractional desktop DPI.
internal fun BoundingBox.offsetPixels(frame: CapturedFrame,dx: Int,dy: Int): BoundingBox {
    if (dx==0 && dy==0) return this
    val px = physical(frame)
    val sx = frame.captureToLogicalX; val sy = frame.captureToLogicalY
    val moved = BoundingBox(left+dx*sx,top+dy*sy,right+dx*sx,bottom+dy*sy)
    val rounded = moved.physical(frame)
    val x=px.x+dx; val y=px.y+dy
    return moved.copy(
        left=if (rounded.x==x) moved.left else Math.nextUp(x*sx),
        top=if (rounded.y==y) moved.top else Math.nextUp(y*sy),
        right=if (rounded.x+rounded.width==x+px.width) moved.right else Math.nextDown((x+px.width)*sx),
        bottom=if (rounded.y+rounded.height==y+px.height) moved.bottom else Math.nextDown((y+px.height)*sy))
}

internal fun OcrWord.move(frame: CapturedFrame,dx: Int,dy: Int) = copy(bounds=bounds.offsetPixels(frame,dx,dy))

// Compare source ink, not a widened sprite or whitespace between paragraph lines.
internal fun Rectangle.sameWordArea(other: Rectangle): Boolean {
    val r=intersection(other)
    return !r.isEmpty && 2L*r.width*r.height >= minOf(width.toLong()*height,other.width.toLong()*other.height)
}

/** A full-page reference certificate, not a second cache of OCR strings or screen images.
 * Crop OCR is context-sensitive. Motion alone cannot authorize an unknown native layout.
 * Compare the MULTISET of spellings, and require a distinct reference box for each word.
 * The words must also share lines exactly as in the reference, in the same order: a regrouped
 * row would become a different translation block. The certificate stores only coordinates,
 * word indices and a digest, not a second copy of text. */
internal class BandWitness private constructor(val lines: List<Rectangle>,private val reference: Signature) {
    /** [rows] lists each line's words, in line order, as indices into the signature order. */
    private class Signature(val spellings: ByteArray,val ends: IntArray,val boxes: FloatArray,val rows: List<IntArray>)

    fun accepts(frame: CapturedFrame,result: OcrScanResult): Boolean {
        val candidate=signature(result)
        if (!reference.spellings.contentEquals(candidate.spellings)) return false
        if (reference.rows.size!=candidate.rows.size) return false
        val matched=BooleanArray(reference.boxes.size/4)
        val pairedWith=IntArray(candidate.boxes.size/4)
        var first=0
        for (end in reference.ends) {
            for (i in first until end) {
                var best=-1
                var distance=Float.POSITIVE_INFINITY
                val top=candidate.boxes[4*i+1]
                val tolerance=2*frame.captureToLogicalY
                // A common word can occur on hundreds of rows. Inspect only the reference
                // baselines in reach, rather than pairing every occurrence with every other.
                var lo=first; var hi=end
                while (lo<hi) {
                    val mid=(lo+hi) ushr 1
                    if (reference.boxes[4*mid+1]<top-tolerance) lo=mid+1 else hi=mid
                }
                for (j in lo until end) {
                    if (reference.boxes[4*j+1]>top+tolerance) break
                    if (matched[j]) continue
                    var d=0f
                    for (k in 0..3) {
                        val scale=if (k%2==0) frame.captureToLogicalX else frame.captureToLogicalY
                        d=maxOf(d,abs(reference.boxes[4*j+k]-candidate.boxes[4*i+k])/scale)
                    }
                    if (d<=2f && d<distance) { best=j; distance=d }
                    if (d==0f) break
                }
                // Ambiguous near-collisions may cause an unnecessary full pass, never an unsafe hit.
                if (best<0) return false
                matched[best]=true
                pairedWith[i]=best
            }
            first=end
        }
        // Words are paired one to one, so equal line counts plus every candidate line mapping
        // onto a reference line, word for word and in order, means identical line membership.
        val rows=reference.rows.mapTo(HashSet()) { it.asList() }
        return candidate.rows.all { row -> row.map { pairedWith[it] } in rows }
    }

    companion object {
        fun from(frame: CapturedFrame,result: OcrScanResult) = BandWitness(
            result.blocks.flatMap { it.lines }.mapNotNull { LineOcrCache.crop(frame,it) },signature(result))

        private fun signature(result: OcrScanResult): Signature {
            val lines=result.blocks.flatMap { it.lines }.filter { it.isNotEmpty() }
            val words=lines.flatten()
            val groups=words.groupBy { it.text }.toSortedMap()
            val digest=MessageDigest.getInstance("SHA-256")
            val out=DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(),digest))
            val boxes=FloatArray(words.size*4)
            val ends=IntArray(groups.size)
            var i=0
            for ((g,entry) in groups.entries.withIndex()) {
                out.writeInt(entry.key.length); out.writeChars(entry.key); out.writeInt(entry.value.size)
                for (word in entry.value.sortedBy { it.bounds.top }) {
                    val b=word.bounds
                    boxes[i++]=b.left; boxes[i++]=b.top; boxes[i++]=b.right; boxes[i++]=b.bottom
                }
                ends[g]=i/4
            }
            // Same order as the boxes: by spelling, then by top, ties in reading order.
            val position=IntArray(words.size)
            words.indices.sortedWith(compareBy({ words[it].text },{ words[it].bounds.top }))
                .forEachIndexed { index,ordinal -> position[ordinal]=index }
            var ordinal=0
            val rows=lines.map { line -> IntArray(line.size) { position[ordinal++] } }
            return Signature(digest.digest(),ends,boxes,rows)
        }
    }
}

internal object BandOcr {
    private const val MIN_CROP_ROWS = 96
    /** Hypotheses come from the same probe lane profiles as FrameMotion. Verify every
     * surviving pixel of a pane (not just some words); an interior edit cannot ride a scroll. */
    fun plan(motion: FrameMotion,previous: OcrScanResult): BandPlan {
        if (!motion.verifiedScroll) return BandPlan(BandFallback.NO_SCROLL)
        val old=motion.from; val now=motion.to
        val a=old.frame.image; val b=now.frame.image
        val w=b.width; val h=b.height
        val lines=previous.blocks.flatMap { it.lines }
        val heights=lines.mapNotNull { row ->
            row.map { it.bounds.physical(old.frame) }.reduceOrNull(Rectangle::union)?.height
        }.sorted()
        val margin=(heights.getOrNull(heights.size/2) ?: 16).coerceAtLeast(1)
        val lanes=mutableListOf<Pair<Rectangle,Int>>()
        fun addPane(box: Rectangle,dy: Int) {
            if (box.isEmpty) return
            val neighbour=lanes.find { (r,d) ->
                d==dy && r.y==box.y && r.height==box.height && r.x+r.width==box.x
            }
            if (neighbour==null) lanes.add(box to dy) else neighbour.first.add(box)
        }
        fun verifiedOverlap(box: Rectangle,dy: Int) = FrameMotion.sameRegion(a,b,
            Rectangle(box.x,box.y+maxOf(0,-dy),box.width,box.height-abs(dy)),dy)
        for (i in old.lanes.indices) {
            val left=i*w/old.lanes.size
            val lane=Rectangle(left,0,(i+1)*w/old.lanes.size-left,h)
            if (lane.isEmpty) continue
            // Ask the existing verifier for its placement of source ink. A sample is
            // merely a hypothesis; prove the complete surviving rectangle exactly below.
            if (FrameMotion.sameRegion(a,b,lane,0)) addPane(lane,0) else {
                val sample=Rectangle(left,0,lane.width,minOf(4,h))
                val shift=(0 until h-sample.height+1 step sample.height).firstNotNullOfOrNull { y ->
                    sample.y=y
                    motion.offset(sample)?.takeIf { it!=0 }
                } ?: return BandPlan(BandFallback.UNEXPLAINED)
                if (verifiedOverlap(lane,shift)) addPane(lane,shift) else {
                    // A fixed browser toolbar/footer can share the moving body's columns.
                    // Never explain an edit inside the overlap as newly revealed content.
                    val row=Rectangle(left,0,lane.width,1)
                    fun fixed(y: Int): Boolean { row.y=y; return FrameMotion.sameRegion(a,b,row,0) }
                    var top=0; var end=h
                    while (top<end && fixed(top)) top++
                    while (end>top && fixed(end-1)) end--
                    val body=Rectangle(left,top,lane.width,end-top)
                    if (!verifiedOverlap(body,shift)) return BandPlan(BandFallback.UNEXPLAINED)
                    addPane(Rectangle(left,0,lane.width,top),0)
                    addPane(body,shift)
                    addPane(Rectangle(left,end,lane.width,h-end),0)
                }
            }
        }
        val moving=lanes.map { it.second }.filter { it!=0 }.distinct()
        if (moving.size!=1) return BandPlan(BandFallback.LANES_DISAGREE)
        val panes=lanes.map { (lane,dy) ->
            val rows=abs(dy)
            val core=Rectangle(lane.x,if (dy<0) lane.y+lane.height-rows else lane.y,lane.width,rows)
            BandPane(lane,dy,core,if (dy==0) core else padded(lane,core,margin))
        }
        if (panes.any { it.crop.height*5L>h*2L }) return BandPlan(BandFallback.TOO_TALL,panes,margin)
        if (panes.any { it.dy!=0 && it.crop.height<MIN_CROP_ROWS }) return BandPlan(BandFallback.SHORT_CONTEXT,panes,margin)
        if (lines.flatten().any { word -> panes.none { it.lane.contains(word.bounds.physical(old.frame)) } })
            return BandPlan(BandFallback.SEAM)
        return BandPlan(BandFallback.NONE,panes,margin)
    }

    private fun padded(lane: Rectangle,core: Rectangle,margin: Int): Rectangle {
        val first=maxOf(lane.y,core.y-margin)
        val last=minOf(lane.y+lane.height,core.y+core.height+margin)
        val contextRows=last-first
        val n=minOf(lane.height,maxOf(MIN_CROP_ROWS,contextRows))
        val top=(first-(n-contextRows)/2).coerceIn(lane.y,lane.y+lane.height-n)
        return Rectangle(lane.x,top,lane.width,n)
    }

    /** With a full-frame inventory, only OCR runs of missing lines. Cached lines inside a
     * margin supply native context, never replacement words. Without inventory (spike E),
     * the entire padded core is read. All rectangles below are in physical capture pixels. */
    suspend fun read(frame: CapturedFrame,lang: String,previous: OcrScanResult,plan: BandPlan,
                     inventory: List<Rectangle>?,cache: LineOcrCache,
                     recognize: suspend (CapturedFrame,String)->OcrScanResult): BandRead {
        require(plan.reason==BandFallback.NONE)
        val start=System.nanoTime()
        val carried=previous.blocks.flatMap { it.lines }.map { row -> row.mapNotNull { word ->
            val box=word.bounds.physical(frame)
            val pane=plan.panes.first { it.lane.contains(box) }
            val moved=word.move(frame,0,pane.dy)
            val dest=moved.bounds.physical(frame)
            moved.takeIf { pane.lane.contains(dest) && !pane.core.intersects(dest) }
        }.toMutableList() }
        val fresh=mutableListOf<List<OcrWord>>()
        val nativeLines=mutableListOf<List<OcrWord>>()
        var hits=0
        for (pane in plan.panes.filter { it.dy!=0 }) {
            val cached=mutableListOf<List<OcrWord>>()
            val missing=mutableListOf<Rectangle>()
            if (inventory==null) missing+=pane.core else {
                var run: Rectangle?=null
                for (line in inventory.filter { pane.core.intersects(it) }.sortedBy { it.y }) {
                    val hit=cache.get(frame,lang,line)
                    if (hit!=null) {
                        run?.let { missing+=it }; run=null
                        cached+=hit; hits++
                    } else {
                        val span=pane.core.intersection(line)
                        run=run?.union(span) ?: span
                    }
                }
                run?.let { missing+=it }
            }
            val found=mutableListOf<List<OcrWord>>()
            for (span in missing) {
                val crop=if (inventory==null) pane.crop else padded(pane.crop,span,plan.margin)
                val image=frame.image.getSubimage(crop.x,crop.y,crop.width,crop.height)
                val result=recognize(frame.copy(image=image),lang)
                for (row in result.blocks.flatMap { it.lines }) {
                    val mapped=row.map { it.move(frame,crop.x,crop.y) }.filter { w ->
                        val box=w.bounds.physical(frame)
                        pane.core.intersects(box) && box.y<span.y+span.height && box.y+box.height>span.y
                    }
                    if (mapped.isNotEmpty()) {
                        found+=mapped
                        // Do not cache a line fragmented by core ownership.
                        if (mapped.size==row.size) nativeLines+=mapped
                    }
                }
            }
            // Source precedence: cached full-context line, then fresh band, then shifted.
            val ink=mutableListOf<Rectangle>()
            for (row in cached+found) {
                val accepted=row.filter { word ->
                    val box=word.bounds.physical(frame)
                    pane.core.intersects(box) && ink.none { it.sameWordArea(box) }
                }
                if (accepted.isNotEmpty()) {
                    fresh+=accepted
                    ink+=accepted.map { it.bounds.physical(frame) }
                }
            }
            carried.forEach { row -> row.removeAll { word ->
                val box=word.bounds.physical(frame)
                ink.any { it.sameWordArea(box) }
            } }
        }
        val blocks=OcrLayoutGrouper.groupLines((carried+fresh).filter { it.isNotEmpty() }.map(::OcrRawLine))
        return BandRead(OcrScanResult(blocks,(System.nanoTime()-start)/1_000_000,"band"),hits,nativeLines)
    }
}
