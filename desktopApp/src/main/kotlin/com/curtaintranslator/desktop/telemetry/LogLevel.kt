package com.curtaintranslator.desktop.telemetry

import java.util.Locale

/** Ordered from most to least severe; a level lets through itself and everything more severe. */
internal enum class LogLevel {
    ERROR, WARN, INFO, DEBUG, TRACE;

    fun allows(record: LogLevel): Boolean = record.ordinal <= ordinal

    companion object {
        val DEFAULT = INFO

        fun parse(value: String?): LogLevel? {
            val name = value?.trim()?.uppercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.name == name }
        }
    }
}
