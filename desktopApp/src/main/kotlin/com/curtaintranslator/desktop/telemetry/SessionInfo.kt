package com.curtaintranslator.desktop.telemetry

import java.util.concurrent.ThreadLocalRandom

/** Identity of one app run as it appears in the first line of its log; never includes paths. */
internal object SessionInfo {
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"

    fun newSessionId(length: Int = TelemetryTuning.SESSION_ID_CHARS): String {
        val random = ThreadLocalRandom.current()
        return String(CharArray(length) { ALPHABET[random.nextInt(ALPHABET.length)] })
    }

    fun pid(): Long = runCatching { ProcessHandle.current().pid() }.getOrDefault(-1L)

    fun startFields(pid: Long, level: LogLevel): String =
        "event=session_start pid=$pid java=${property("java.version")} os=${property("os.name")} " +
            "osVersion=${property("os.version")} arch=${property("os.arch")} level=${level.name}"

    private fun property(key: String): String = token(System.getProperty(key)?.takeIf { it.isNotBlank() } ?: "unknown")
}
