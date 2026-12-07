package com.curtaintranslator.desktop.overlay

/** Every typography tuning constant (glyph mask cache, warm-up, page font vote) in one place. */
internal object TypographyTuning {
    /** Em size, in pixels, at which every candidate face is rendered and compared. */
    const val MASK_EM_PX = 32

    /** Glyph masks kept, least recently used evicted first. */
    const val MASK_CACHE_CAPACITY = 4096

    /** Side of each rendering thread's initial drawing surface; it grows for a larger glyph. */
    const val SCRATCH_PX = 48
}
