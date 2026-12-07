package com.curtaintranslator.desktop.translation

/** Every timing and size knob of the translation path, in one place. */
internal object TranslationTuning {
    /** Longest provider-side wait honoured for a Retry-After header. */
    const val MAX_RETRY_AFTER_MS = 2_000L

    /** Provider-side wait before retrying a throttled or failed chunk without Retry-After. */
    const val DEFAULT_RETRY_MS = 100L
}
