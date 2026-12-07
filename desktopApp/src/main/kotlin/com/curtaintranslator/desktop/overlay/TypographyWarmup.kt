package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.util.ReadingLog
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Every typography tuning constant (glyph mask cache, warm-up, page font vote) in one place. */
internal object TypographyTuning {
    /** Em size, in pixels, at which every candidate face is rendered and compared. */
    const val MASK_EM_PX = 32

    /**
     * Glyph masks kept, least recently used evicted first. Holds the warm-up set (about 100 characters
     * for each of the ~40 candidate faces) plus a page's other glyphs; about 5 MB when full.
     */
    const val MASK_CACHE_CAPACITY = 8192

    /** Side of each rendering thread's initial drawing surface; it grows for a larger glyph. */
    const val SCRATCH_PX = 48

    /**
     * Warmed first to last: lowercase and uppercase letters roughly by frequency in English and Spanish
     * text, digits, the accented letters of the Latin source languages, then the punctuation that sticks
     * to sampled words.
     */
    const val WARM_GLYPHS = "eaosrnidltcumphgbfyvqwkjxz" + "ESACTDPMLRIBNOGHFUVWYJKQXZ" + "0123456789" +
        "áéíóúñüàèìòùâêîôûçäöëïãõœ" + "ÁÉÍÓÚÑ" + ".,:;!?¿¡'\"()-/@#%&+"

    const val WARMUP_THREAD = "curtain-typography-warmup"
}

/**
 * Pre-renders the candidate glyph masks the page font vote and the patch matcher look up most, once per
 * process, on a background daemon thread, so the first page does not pay cold rendering while it paints.
 * [start] is idempotent and returns at once: safe on the Swing EDT, at app launch and when a reading
 * session starts. Logs `event=typography_warmup masks=<rendered> warmMs=<ms>` when it ends.
 *
 * Threading: `started` admits exactly one launch from any thread; `done` publishes the outcome to every
 * caller. The work itself runs only on the launched thread.
 */
internal class TypographyWarmup(
    private val warm: () -> Int = { GlyphMaskCache.warm(TypographyTuning.WARM_GLYPHS) },
    private val launch: (Runnable) -> Unit = { task ->
        // Below normal priority: the warm-up must not compete with OCR or the EDT at session start.
        Thread(task, TypographyTuning.WARMUP_THREAD).apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }.start()
    },
) {
    private val started = AtomicBoolean()
    private val done = CompletableFuture<Int>()

    /** Starts the warm-up unless it already started; the future completes with the masks rendered. */
    fun start(): CompletableFuture<Int> {
        if (started.compareAndSet(false, true)) {
            try { launch(Runnable(::run)) }
            catch (e: Exception) {
                ReadingLog.error("typography_warmup", e)
                done.completeExceptionally(e)
            }
        }
        return done
    }

    private fun run() {
        val begin = System.nanoTime()
        try {
            val masks = warm()
            ReadingLog.event("event=typography_warmup masks=$masks warmMs=${(System.nanoTime() - begin) / 1_000_000}")
            done.complete(masks)
        } catch (e: Exception) {
            ReadingLog.error("typography_warmup", e)
            done.completeExceptionally(e)
        }
    }

    companion object {
        private val shared = TypographyWarmup()

        /** The process-wide warm-up: idempotent and non-blocking, see [TypographyWarmup]. */
        fun start(): CompletableFuture<Int> = shared.start()
    }
}
