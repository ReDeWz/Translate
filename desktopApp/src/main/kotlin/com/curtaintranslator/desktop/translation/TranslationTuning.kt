package com.curtaintranslator.desktop.translation

/** Every timing and size knob of the translation path, in one place. */
internal object TranslationTuning {
    /** Requests each engine may run at once for keys that some viewport still wants. */
    const val FAST_WEB_LANES = 3
    const val DEEPL_LANES = 1
    const val OLLAMA_LANES = 1

    /** In-flight requests whose keys left the viewport stop holding a lane, but an engine never has
     * more than its lanes plus this many requests in flight. */
    const val EXTRA_IN_FLIGHT = 2

    /** Keys in the first viewport batch after a viewport change: the ones nearest the curtain. */
    const val FIRST_VIEWPORT_BATCH = 8

    const val DEEPL_BATCH_SIZE = 40
    const val OLLAMA_BATCH_SIZE = 12

    /** Longest provider-side wait honoured for a Retry-After header. */
    const val MAX_RETRY_AFTER_MS = 2_000L

    /** Provider-side wait before retrying a throttled or failed chunk without Retry-After. */
    const val DEFAULT_RETRY_MS = 100L
}
