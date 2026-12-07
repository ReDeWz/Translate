package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.telemetry.TraceContext
import com.curtaintranslator.desktop.util.ReadingLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.future.await
import java.awt.image.BufferedImage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.floor

/** Without a page inventory, stay inside the source slots. Coordinates are capture pixels. */
internal data class PatchContext(val family: String? = null, val bottomLimit: Int = 0)

internal class PageTypography(
    val family: Lazy<String>,
    private val blocks: List<OcrTextBlock>,
    private val sy: Float,
    private val height: Int,
) {
    fun contextFor(block: OcrTextBlock): PatchContext {
        val b = block.bounds
        val next = blocks.asSequence().filter { it !== block }.map { it.bounds }
            .filter { it.left < b.right && it.right > b.left && it.bottom > b.bottom }
            .minOfOrNull { floor(it.top / sy + 0.0001f).toInt() } ?: height
        return PatchContext(family.value, next)
    }
}

/**
 * Suspends until this page family is known without blocking the thread. If nobody started the vote yet,
 * it runs here rather than waiting behind the background executor.
 */
internal suspend fun Lazy<String>.awaitFamily(): String = if (this is FamilyVote) await() else value

/**
 * One page's font family vote: one informative word per block, matched against every candidate face, the
 * most frequent family wins. It is a [Lazy] so the scan coordinator can compare page families without
 * forcing a vote; [value] waits for it.
 *
 * Threading: the first thread to claim the vote runs it, either the background executor or a consumer
 * that needs the family first; every other reader waits on `result`. The samples are pixel copies taken
 * when the vote was created, so the vote never reads the frame. `superseded` (set by the next page) lets
 * the background skip a vote nobody waits for; a consumer can still claim it later.
 */
internal class FamilyVote private constructor(
    private val samples: List<Pair<SourceWord, WordPixels>>,
    /** The family in effect before this vote: the previous page's family, else the default family. */
    private val prior: String,
    val retained: Boolean,
    private val trace: String?,
    settled: String?,
) : Lazy<String> {
    private val claimed = AtomicBoolean(settled != null)
    private val result = CompletableFuture<String>().also { if (settled != null) it.complete(settled) }
    private val waitingSinceNs = AtomicLong()
    @Volatile var superseded = false

    constructor(samples: List<Pair<SourceWord, WordPixels>>, prior: String, retained: Boolean, trace: String?) :
        this(samples, prior, retained, trace, null)

    override val value: String get() {
        if (!result.isDone) waitFor()
        return result.join()
    }

    override fun isInitialized() = result.isDone

    suspend fun await(): String {
        if (!result.isDone) waitFor()
        // A copy: cancelling this waiter must not cancel the vote other consumers wait on.
        return result.copy().await()
    }

    /** The background task. Skips a superseded vote; whoever needs it later runs it then. */
    fun runInBackground() {
        if (!superseded && claimed.compareAndSet(false, true)) run()
    }

    private fun waitFor() {
        waitingSinceNs.compareAndSet(0L, System.nanoTime())
        if (claimed.compareAndSet(false, true)) run()
    }

    private fun run() {
        val outer = TraceContext.swap(trace)
        val begin = System.nanoTime()
        try {
            val family = try { tally() } catch (e: Exception) {
                ReadingLog.error("font_vote", e)
                prior
            }
            val end = System.nanoTime()
            val waitedFrom = waitingSinceNs.get()
            val blockedMs = if (waitedFrom == 0L) 0L else (end - maxOf(waitedFrom, begin)) / 1_000_000
            ReadingLog.event("event=font_vote family=${family.replace(' ', '_')} samples=${samples.size} " +
                "voteMs=${(end - begin) / 1_000_000} blockedMs=$blockedMs retained=$retained switched=${family != prior}")
            result.complete(family)
        } finally {
            // An Error escaped: it still reaches the thread's crash handler, but waiters get a family.
            if (!result.isDone) result.complete(prior)
            TraceContext.swap(outer)
        }
    }

    private fun tally(): String {
        val votes = samples.mapNotNull { (word, pixels) ->
            val evidence = StyleSampler.sample(pixels, bullet = word.isBullet)
            val pigment = evidence.pigment ?: return@mapNotNull null
            GlyphMaskCache.match(pixels, word, pigment, secondaryInks = evidence.secondaryInks).family
        }.groupingBy { it }.eachCount()
        return votes.keys.maxWithOrNull(compareBy<String> { votes.getValue(it) }
            .thenBy { GlyphMaskCache.isUiFamily(it) }.thenBy { it }) ?: GlyphMaskCache.defaultFamily
    }

    override fun toString() = if (result.isDone) "FamilyVote(${result.join()})" else "FamilyVote(pending)"

    companion object {
        fun settled(family: String) = FamilyVote(emptyList(), family, retained = false, trace = null, settled = family)
    }
}

/**
 * OCR owns no page ID. Recognise a continuing viewport by overlapping content and glyph samples relative
 * to the word, not absolute screen positions or delivery order. A new page's vote starts on [background]
 * as soon as [forPage] returns, so it overlaps the translation wait instead of running when the first
 * patch is prepared.
 *
 * Threading: [forPage] is called by one recognition at a time (the scan coordinator's OCR loop); its
 * `previous` and `family` fields are read and replaced under this object's monitor, so a misplaced
 * concurrent call cannot tear them. Votes publish their result through [FamilyVote].
 */
internal class FontFamilyVote(private val background: Executor = Dispatchers.Default.asExecutor()) {
    private var previous = emptySet<Long>()
    private var family = FamilyVote.settled(GlyphMaskCache.defaultFamily)

    fun forPage(image: BufferedImage, blocks: List<OcrTextBlock>, sx: Float, sy: Float): PageTypography {
        // One informative glyph sample per block, one vote per block. A toolbar or
        // a long paragraph must not acquire more votes just by containing more words.
        val samples = blocks.mapNotNull { block ->
            val word = block.pixelRows(image, sx, sy).asSequence().flatten()
                .maxByOrNull { it.text.count(Char::isLetterOrDigit) } ?: return@mapNotNull null
            val r = word.box
            var hash = (block.text.hashCode().toLong() * 31 + r.width) * 31 + r.height
            for (j in 1..3) for (i in 1..7) {
                hash = hash * 31 + image.getRGB(r.x + r.width * i / 8, r.y + r.height * j / 4)
            }
            hash to word
        }
        val keys = samples.mapTo(mutableSetOf()) { it.first }
        val vote: FamilyVote
        val started: Boolean
        synchronized(this) {
            val overlap = keys.count { it in previous }
            val old = family
            started = previous.isEmpty() || overlap * 2 < maxOf(previous.size, keys.size)
            if (started) {
                family = if (samples.isEmpty()) FamilyVote.settled(GlyphMaskCache.defaultFamily) else {
                    // Retain only a style that actually resolved; an unevaluated vote is not proof of it.
                    val prior = if (old.isInitialized()) old.value else GlyphMaskCache.defaultFamily
                    FamilyVote(samples.map { (_, word) -> word to WordPixels(image, word.box) }, prior,
                        retained = overlap > 0 && old.isInitialized(), trace = TraceContext.current())
                }
                old.superseded = true
            }
            previous = keys
            vote = family
        }
        if (started && !vote.isInitialized()) {
            // A rendered survivor may need restyling: resolve a retained page's vote here, on the OCR
            // worker, so the scene compares actual names without blocking tracking. A new page votes in
            // the background while recognition returns and provider requests start.
            if (vote.retained) vote.value else background.execute(vote::runInBackground)
        }
        return PageTypography(vote, blocks, sy, image.height)
    }
}
