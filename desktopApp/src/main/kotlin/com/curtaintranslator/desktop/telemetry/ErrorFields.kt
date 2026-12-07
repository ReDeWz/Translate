package com.curtaintranslator.desktop.telemetry

import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Privacy-safe description of a throwable: `type=<SimpleName> at=<own frames> cause=<SimpleName|none>`.
 * Messages are never read: they can carry OCR text, URLs, keys or paths.
 */
internal object ErrorFields {
    fun describe(error: Throwable): String = buildString {
        append("type=").append(typeName(error))
        append(" at=").append(ownFrames(error))
        append(" cause=").append(error.cause?.let(::typeName) ?: "none")
    }

    fun typeName(error: Throwable): String =
        error.javaClass.simpleName.ifEmpty { error.javaClass.name.substringAfterLast('.') }

    /** Up to [TelemetryTuning.ERROR_FRAMES] frames from our own packages, innermost first, joined by `<`. */
    fun ownFrames(error: Throwable): String {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth <= TelemetryTuning.ERROR_CAUSE_DEPTH && seen.add(current)) {
            val frames = current.stackTrace
                .asSequence()
                .filter { it.className.startsWith(TelemetryTuning.OWN_PACKAGE) }
                .take(TelemetryTuning.ERROR_FRAMES)
                .joinToString("<") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            if (frames.isNotEmpty()) return frames
            current = current.cause
            depth++
        }
        return "none"
    }

    /** A machine code for `reason=`: lower case `[a-z0-9_]+`; anything else becomes `_`. */
    fun reasonCode(reason: String): String {
        val lower = reason.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return "unspecified"
        return buildString(lower.length) {
            for (c in lower) append(if (c in 'a'..'z' || c in '0'..'9' || c == '_') c else '_')
        }
    }
}
