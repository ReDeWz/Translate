package com.curtaintranslator.desktop.translation

import java.time.Duration

/** Every timing and size knob of the translation path, in one place. */
internal object TranslationTuning {
    val FAST_WEB_CONNECT_TIMEOUT: Duration = Duration.ofMillis(2_000)
    val FAST_WEB_REQUEST_TIMEOUT: Duration = Duration.ofMillis(2_500)

    /** A Fast Web chunk the primary endpoint has not answered by then also goes to the backup endpoint. */
    const val FAST_WEB_HEDGE_AFTER_MS = 800L

    val DEEPL_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(6)
    val DEEPL_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(15)

    val OLLAMA_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(4)
    val OLLAMA_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(45)
    val OLLAMA_MODELS_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
    val OLLAMA_MODELS_REQUEST_TIMEOUT: Duration = Duration.ofSeconds(3)

    /** A connection warm-up may wait longer than a translation: nobody is waiting for its answer. */
    val WARM_UP_TIMEOUT: Duration = Duration.ofSeconds(5)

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

    /** Items per Ollama request, for both the queue's batches and the provider's own chunks. */
    const val OLLAMA_BATCH_SIZE = 12

    /** Ollama num_predict: a base for the JSON wrapper, tokens per item for its id, plus one token per
     * input character (an upper bound even for scripts with one token per character). */
    const val OLLAMA_PREDICT_BASE = 64
    const val OLLAMA_PREDICT_PER_ITEM = 16
    const val OLLAMA_PREDICT_MIN = 256
    const val OLLAMA_PREDICT_MAX = 8_192

    /** While the disk cache loads, a key waits at most this long (from its arrival) before going out. */
    const val DISK_LOAD_WAIT_MS = 300L

    /** Longest provider-side wait honoured for a Retry-After header. */
    const val MAX_RETRY_AFTER_MS = 2_000L

    /** Provider-side wait before retrying a throttled or failed chunk without Retry-After. */
    const val DEFAULT_RETRY_MS = 100L
}
