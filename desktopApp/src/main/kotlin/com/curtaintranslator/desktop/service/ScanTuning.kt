package com.curtaintranslator.desktop.service

/** Timing constants of the scan coordinator, so OCR pacing and the full-capture cadence change in one place. */
internal object ScanTuning {
    /** While a page keeps changing (video, carousel, animation), paced OCR starts at most once per this
     * interval, start to start. The first read and a verified scroll are never paced. */
    const val PACED_INTERVAL_NS = 350_000_000L

    /** A page counts as settled when an exposure finds it unchanged for at least this long after its last
     * change (three exposures at the verify cadence). A paced change that follows a settled page is not a
     * stream and starts as soon as the OCR worker is idle. */
    const val SETTLED_NS = 135_000_000L

    /** Duty-cycle guard while a page keeps changing: the next paced read starts no sooner than
     * 1/[PACED_IDLE_DIVISOR] of the previous paced read's duration after it ended, so a stream keeps the
     * worker busy at most 80% of the time even when one read takes longer than [PACED_INTERVAL_NS]. */
    const val PACED_IDLE_DIVISOR = 4L

    /** Full captures while the strip camera has no coverage, or after it saw motion. */
    const val FULL_VERIFY_INTERVAL_NS = 45_000_000L

    /** Full captures while sampled strips are quiet. Popups outside the strip columns are noticed by this
     * check until dirty regions replace it. */
    const val FULL_EXACT_INTERVAL_NS = 900_000_000L
}
